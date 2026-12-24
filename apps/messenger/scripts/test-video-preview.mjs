// Run with Playwright and CHROME_EXECUTABLE or the Playwright Chromium.
// No service or real devices. Route only the APK's pages, use Chromium's synthetic
// camera/mic and exchange WebRTC descriptions in memory between browser contexts.
import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {runInNewContext} from 'node:vm';
import {chromium} from 'playwright';
import {checkConferenceProtection} from './test-conference-protection.mjs';
import {library,media} from '../../../scripts/messenger-call-worker.mjs';
import {groupInvitation} from '../android/app/src/main/assets/messenger-group-call/protocol.mjs';
import {bound,envelope,knownRoom,users} from '../../../tests/fixtures/group-call/fixture.mjs';

const browser = await chromium.launch({
  executablePath:process.env.CHROME_EXECUTABLE || undefined,
  args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream',
    '--autoplay-policy=no-user-gesture-required','--allow-loopback-in-peer-connection'],
});
const origin = 'https://appassets.androidplatform.net';
const assets = new URL('../android/app/src/main/assets/', import.meta.url);
const portrait = {width:390,height:820};
const errors = [];
async function phone(group) {
  const dir = group ? 'messenger-group-call/' : 'messenger-call/';
  const page = await browser.newPage({permissions:['camera','microphone'],hasTouch:true,isMobile:true,
    viewport:portrait,deviceScaleFactor:2});
  page.setDefaultTimeout(12000);
  page.on('pageerror', e => errors.push(e.message));
  const scripts = group ? ['/group.mjs','/protocol.mjs','/mesh.mjs'] : ['/client.js'];
  await page.route('**/*', async route => {
    const url = new URL(route.request().url()), path = url.pathname;
    if (url.origin !== origin) return route.abort();
    if (path === '/media-library.js' || path === '/media.js') {
      return route.fulfill({contentType:'text/javascript',body:path === '/media-library.js' ? library : media});
    }
    const file = path === '/' ? dir+'index.html' :
      ['/controls.js','/camera-mask.js','/voice-chain.js','/voice-worklet-source.js'].includes(path) ? 'messenger-call'+path :
      scripts.includes(path) ? dir+path.slice(1) : undefined;
    if (!file) return route.abort();
    await route.fulfill({contentType:path === '/' ? 'text/html' : 'text/javascript',
      body:await readFile(new URL(file,assets))});
  });
  await page.addInitScript(() => {
    window.signals = [];
    window.peers = [];
    window.inputs = [];
    window.cameras = [];
    window.cameraSubmissions = [];
    window.submitted = [];
    const capture = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = async constraints=>{
      const stream = await capture(constraints);
      window.inputs.push(...stream.getAudioTracks());
      window.cameras.push(...stream.getVideoTracks());
      return stream;
    };
    window.RTCPeerConnection = class extends RTCPeerConnection {
      constructor(...args) {super(...args); window.peers.push(this);}
      addTrack(track,...args) {
        if (track.kind==='audio') window.submitted.push(track);
        if (track.kind==='video') window.cameraSubmissions.push(track);
        return super.addTrack(track,...args);
      }
    };
    window.taps = 0;
    window.MessengerCall = window.MessengerGroupCall = {
      maskFailure(){window.failed=true;},ready(){},canCaptureCamera:()=>true,callActivity(){},activeSpeaker(){},status(){},
      voiceChanged(value){window.voiceAck=value;},voiceFailure(){window.failed=true;},
      toggleVideoControls(){window.taps++;},
      // Android detection is exercised separately. Here verify that the
      // renderer sends the selected frame and honours full-cover results.
      trackMask(w,h,setup,luma) {
        if (setup==='clear') { window.mode = null; return ''; }
        if (w<32 || h<32 || w>240 || h>240 || w%2 || h%2 || atob(luma).length!==w*h) throw Error();
        if (setup) {
          window.mode = setup==='faces'?'faces':JSON.parse(setup);
          window.scans = 0;
        }
        window.scans++;
        return JSON.stringify(window.missing ? [[0,0,1,1]] : [[.25,.25,.75,.75]]);
      },
      contribution(raw){window.offer=JSON.parse(raw);},verified(){window.verified=true;},
      linksReady(){window.started=true;},send(raw){window.signals.push(JSON.parse(raw));},
      failed(){window.failed=true;},failure(){window.failed=true;},protectionFailure(){window.failed=true;},
    };
  });
  await page.goto(origin);
  assert.equal(await page.locator('#self-view').isVisible(),false);
  return page;
}

const command = (page, message) => page.evaluate(m=>window.groupCommand(JSON.stringify(m)), message);
async function connect(pages,group,saving,masked=false) {
  const keys=pages.map(()=>randomBytes(32).toString('base64url'));
  if (group) {
    const room = knownRoom();
    const invite = envelope(users[0],room,groupInvitation(room,users[0],true));
    const events = await Promise.all(pages.map(async (p,i) => {
      await command(p,{op:'accept',invite,room,self:users[i],device:'PHONE'+i,
        consent:{camera:i!==1,microphone:true,receiveOnly:i===1,stun:false}});
      await p.waitForFunction(()=>window.offer);
      return envelope(users[i],room,await p.evaluate(()=>window.offer));
    }));
    await Promise.all(pages.map(async p => {
      for (const event of events) await command(p,{op:'event',event,room,device:bound(event.sender,event.content),
        media:keys[users.indexOf(event.sender)]});
      await p.waitForFunction(()=>window.verified);
      await p.evaluate(room=>setInterval(()=>window.groupCommand(JSON.stringify({op:'lease',room})),750),room);
      await command(p,{op:'start',reduceVideo:saving,maskOnStart:masked&&p===pages[0],voiceEffect:masked?'Deep':saving?'Lower':'Original'});
      await p.waitForFunction(()=>window.started);
    }));
  } else {
    for (const [i,p] of pages.entries()) await p.evaluate(([caller,save,mediaKeys,mask])=>
      window.callStart(caller,true,false,null,false,true,false,false,save,mediaKeys,save?'Lower':'Original',mask),
      [i===0,saving,[keys[i],keys[1-i]],masked&&i===0]);
  }
  // Three offers plus three answers, or accept/offer/answer for one-to-one.
  let delivered=0;
  const deadline = Date.now()+15000;
  while (delivered<(group?6:3)) {
    assert.ok(Date.now()<deadline,'Timed out waiting for call signalling');
    for (const [i,p] of pages.entries()) {
      for (const box of await p.evaluate(()=>window.signals.splice(0))) {
        if (group) await command(pages[users.indexOf(box.to)],{op:'receive',box});
        else await pages[1-i].evaluate(data=>window.callReceive(data),box);
        delivered++;
      }
    }
    await new Promise(r=>setTimeout(r,30));
  }
  await Promise.all(pages.map(async (p,i) => {
    await p.waitForFunction(group => {
      const players = [...document.querySelectorAll(group?'figure video':'#picture')];
      return players.length === (group?2:1) && players.every(v=>v.currentTime>0) && players.some(v=>v.videoWidth>0);
    },group);
    if (masked && i===0) {
      assert.equal(await p.evaluate(group => window.cameraSubmissions.length===(group?2:1)
        && window.cameraSubmissions.every(t=>!window.cameras.includes(t) && t.readyState==='live'),group),true,
        'No raw video may be attached during masked setup');
    } else if (!group || i!==1) {
      await p.waitForFunction(([group,saving])=>{
        const senders = window.peers.flatMap(pc=>pc.getSenders());
        const video = senders.filter(s=>s.track?.kind==='video');
        return video.length===(group?2:1) && video.every(s=>{
          const e = s.getParameters().encodings[0], c = s.track.getConstraints();
          return saving ? e.maxBitrate===(group?140000:240000) && e.maxFramerate===10 &&
            c.frameRate.max===12 && c.width.max===384 && c.height.max===288 :
            e.maxBitrate==null && c.width?.max!==384;
        }) && senders.every(s=>s.track?.kind!=='audio' || s.getParameters().encodings[0].maxBitrate==null);
      },[group,saving]);
    } else assert.equal(await p.evaluate(()=>window.peers.some(pc=>pc.getSenders().some(s=>s.track?.kind==='video'))),false);
    assert.equal(await p.locator('#self-view').isVisible(),!group || i!==1,'No self view for a camera-free answer');
    if (saving) {
      assert.equal(await p.evaluate(group=>{
        const raw=window.inputs[0];
        window.audioTracks=()=>window.peers.flatMap(pc=>pc.getSenders().map(s=>s.track).filter(t=>t?.kind==='audio'));
        return window.inputs.length===1 && !raw.enabled && (!group || raw.readyState==='ended') &&
          window.submitted.length===(group?2:1) && window.submitted.every(t=>t!==raw) &&
          window.audioTracks().every(t=>t!==raw && t.enabled && t.readyState==='live');
      },group),true,'Only the locally processed microphone can reach a peer');
      if (!group) {
        for (const effect of ['Higher','Deep','Bright']) {
          await p.evaluate(value=>window.callVoice(value),effect);
          await p.waitForFunction(value=>window.voiceAck===value,effect);
        }
        assert.equal(await p.evaluate(()=>window.submitted[0].readyState==='ended' &&
          window.audioTracks().every(t=>t!==window.inputs[0] && t!==window.submitted[0])),true);
      }
      for (const muted of [true,false]) {
        if (group) await command(p,{op:'mute',value:muted});
        else await p.evaluate(value=>window.callMute(value),muted);
        assert.equal(await p.evaluate(value=>window.audioTracks().every(t=>t.enabled===!value) &&
          !window.inputs[0].enabled,muted),true,'Mute must never restore the original track');
      }
      await p.waitForFunction(async()=> {
        const stats=await Promise.all(window.peers.map(pc=>pc.getStats()));
        return stats.every(report=>Array.from(report.values()).some(entry=>
          entry.type==='inbound-rtp' && entry.kind==='audio' && entry.totalSamplesReceived>0));
      });
    }
  }));
}

async function drag(page,selector,target) {
  const b = await page.locator(selector).boundingBox();
  const client = await page.context().newCDPSession(page);
  const touch = (type,point) => client.send('Input.dispatchTouchEvent',{type,touchPoints:point?[point]:[]});
  // Move the finger over several frames and lift, then tap the new position.
  const x=b.x+b.width*.3, y=b.y+b.height*.7;
  await touch('touchStart',{x,y});
  for(let i=1;i<=8;i++) {
    const t=1-(1-i/8)**2;
    await touch('touchMove',{x:x+(target.x-x)*t,y:y+(target.y-y)*t});
  }
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  await touch('touchEnd');
  await client.detach();
}

async function check(pages,group) {
  const page=pages[0], view=page.locator('#self-view'), toggle=page.locator('#toggle-self-view');
  const bounds=()=>view.boundingBox(), reduced=()=>view.evaluate(v=>v.classList.contains('minimised'));
  const stage=page.locator(group?'main':'#picture');
  async function setReduced(value) {
    await page.getByRole('button',{name:value?/Minimise self view/:/Restore self view/}).tap();
    // On a mobile page, the synthesised click can arrive after touchend.
    await page.waitForFunction(expected=>document.querySelector('#self-view').classList.contains('minimised')===expected,value);
  }
  await page.evaluate(()=>{
    const self=document.querySelector('#self-view video');
    window.initialStream=self.srcObject;
    window.initialTracks=self.srcObject.getTracks();
    window.callPreviewInsets(80,120);
  });
  assert.deepEqual(await stage.boundingBox(),{x:0,y:0,...portrait});
  assert.equal(await page.locator(group?'figure video':'#picture').first().evaluate(v=>getComputedStyle(v).objectFit),'cover');
  if (group) {
    const tiles = await page.locator('figure').evaluateAll(fs=>fs.map(f=>[f.clientWidth,f.clientHeight]));
    assert.equal(tiles.length,2);
    assert.ok(tiles.every(([w,h])=>w===390 && h>=408));
    assert.ok(await page.locator('figcaption').evaluateAll(labels=>
      labels.every(label=>label.getBoundingClientRect().bottom<=window.innerHeight-120)));
    await command(page,{op:'focus',value:1});
    await page.waitForFunction(()=>document.querySelector('figure.focus').clientHeight>600);
    await command(page,{op:'focus',value:-1});
  }
  const first = await bounds();
  assert.ok(first.x>180 && first.y>=80 && first.width>=90 && first.height>=90);
  await drag(page,'#self-view',{x:1,y:818});
  const moved = await bounds();
  assert.ok(moved.x<30 && moved.y>portrait.height/2 && moved.y+moved.height<=700);
  assert.equal(await reduced(),false);
  await setReduced(true);
  const mini = await bounds();
  assert.equal(mini.width,48);
  assert.equal(mini.height,48);
  assert.equal(await view.locator('video').isVisible(),false);
  const receiving = group?'figure[data-seat="0"] video':'#picture';
  const before = await pages[1].locator(receiving).evaluate(player=>player.getVideoPlaybackQuality().totalVideoFrames);
  await pages[1].waitForFunction(([selector,n])=>
    document.querySelector(selector).getVideoPlaybackQuality().totalVideoFrames>n+2,[receiving,before]);
  await drag(page,'#toggle-self-view',{x:388,y:2});
  assert.equal(await reduced(),true,'Dragging the restore button must never activate it');
  assert.ok((await bounds()).x>300);
  await setReduced(false);
  assert.deepEqual(await bounds(),first);
  await page.locator('#move-self-view').tap({position:{x:12,y:48}});
  await page.waitForFunction(()=>document.querySelector('#self-view').getBoundingClientRect().y>400);
  assert.ok((await bounds()).y>400);
  await toggle.press('Space');
  assert.equal(await reduced(),true);
  await toggle.press('Enter');
  assert.equal(await reduced(),false);
  assert.equal(await page.evaluate(()=>window.taps),0);
  await page.touchscreen.tap(48,220);
  await page.waitForFunction(()=>window.taps>0);
  assert.equal(await page.evaluate(()=>window.taps),1,'Only remote taps toggle native controls');
  for(const [width,height,top,bottom,left,right] of [
    [320,568,68,156,0,0],[844,390,52,86,42,14],[584,286,64,96,10,22],[284,188,60,80,12,16],
  ]) {
    await page.setViewportSize({width,height});
    await page.evaluate(values=>window.callPreviewInsets(...values),[top,bottom,left,right]);
    assert.deepEqual(await stage.boundingBox(),{x:0,y:0,width,height});
    const b=await bounds();
    assert.ok(b.x>=left && b.y>=top && b.x+b.width<=width-right && b.y+b.height<=height-bottom);
    assert.ok(b.height>=48 && b.width>=48);
    if(group && width===844) {
      assert.ok(await page.locator('figure').evaluateAll(fs=>fs.every(f=>f.clientHeight===390)));
      assert.ok(await page.locator('figcaption').evaluateAll(labels=>labels.every(label=>{
        const r=label.getBoundingClientRect();
        return r.left>=42 && r.right<=830 && r.bottom<=304;
      })));
    }
    await setReduced(true);
    await setReduced(false);
  }
  await page.evaluate(()=>window.callPreviewInsets(150,60));
  assert.equal(await view.isVisible(),false);
  await page.evaluate(()=>window.callPreviewInsets(0,0));
  assert.equal(await view.isVisible(),true);
  assert.equal(await page.evaluate(()=>{
    const self=document.querySelector('#self-view video');
    return self.srcObject === window.initialStream && !self.paused &&
      window.initialTracks.every(t=>t.readyState==='live' && t.enabled && self.srcObject.getTracks().includes(t));
  }),true,'Moving and minimising must retain all live tracks');
  const camera = value=>group ? command(page,{op:'camera',value}) : page.evaluate(on=>window.callCamera(on),value);
  await camera(false);
  await view.waitFor({state:'hidden'});
  await camera(true);
  await view.waitFor({state:'visible'});
  await view.locator('video').evaluate(v=>{if(!v.srcObject.getVideoTracks()[0]?.enabled) throw Error('No camera');});
  if (!group) {
    await page.evaluate(()=>window.callMask(true));
    await page.locator('#mask-editor video').waitFor({state:'visible'});
    await page.waitForFunction(()=>document.querySelector('#mask-editor video')?.videoWidth>0);
    const bounds = await page.locator('#mask-editor video').boundingBox();
    await page.mouse.move(bounds.x + bounds.width*.2,bounds.y + bounds.height*.2);
    await page.mouse.down();
    await page.mouse.move(bounds.x + bounds.width*.8,bounds.y + bounds.height*.8,{steps:6});
    await page.mouse.up();
    assert.equal(await page.locator('#mask-editor span').count(),1);
    await page.getByRole('button',{name:'Solid cover'}).click();
    await page.locator('#mask-editor').waitFor({state:'hidden'});
    await page.waitForFunction(()=>{
      const sender = window.peers.at(-1).getSenders().find(s=>s.track?.kind==='video');
      if (!sender || window.cameras.includes(sender.track)) return false;
      const v=document.querySelector('#self-view video');
      if (v.readyState<2) return false;
      const ctx=document.createElement('canvas').getContext('2d');
      ctx.drawImage(v,0,0,100,100);
      const masked=ctx.getImageData(42,42,16,16).data;
      const clear=ctx.getImageData(0,0,98,12).data;
      return masked.every((val,i)=>i%4===3||val<10) && clear.some((val,i)=>i%4!==3&&val>30);
    });
    await camera(false);
    await view.waitFor({state:'hidden'});
    assert.equal(await page.evaluate(()=>window.cameras.every(t=>t.readyState==='ended')),true);
    await camera(true);
    await view.waitFor({state:'visible'});
    assert.equal(await page.evaluate(()=>window.peers.at(-1).getSenders()
      .some(s=>s.track?.kind==='video'&&!window.cameras.includes(s.track))),true);
  }
  for (const p of pages) {
    assert.equal(await p.evaluate(()=>Boolean(window.failed)),false);
    if (group) await command(p,{op:'stop'}); else await p.evaluate(()=>window.callStop());
    await p.locator('#self-view').waitFor({state:'hidden'});
    assert.equal(await p.evaluate(()=>window.inputs.concat(window.submitted,window.cameras).every(t=>t.readyState==='ended')),true);
  }
  assert.deepEqual(errors,[]);
}
try {
  const code = await readFile(new URL('messenger-call/conference-data.js',assets),'utf8');
  const captured = [];
  const mediaDevices = {getUserMedia(request){assert.equal(this,mediaDevices);captured.push(request);return request;}};
  runInNewContext(code,{navigator:{mediaDevices}});
  assert.equal(captured.length,0);
  const audioOnly={audio:true,video:false};
  assert.equal(mediaDevices.getUserMedia(audioOnly),audioOnly);
  const audio={echoCancellation:true}, deviceId={exact:'local'};
  const sample = mediaDevices.getUserMedia({audio,video:{deviceId,frameRate:{max:6}}});
  assert.equal(sample.video.deviceId,deviceId);
  assert.equal(sample.audio,audio);
  assert.equal(sample.video.frameRate.max,6);
  assert.equal(sample.video.width.max,384);
  assert.equal(mediaDevices.getUserMedia({video:true}).video.height.max,288);
  assert.equal(mediaDevices.getUserMedia({video:{width:{exact:640}}}).video.width.exact,640);
  assert.equal(mediaDevices.getUserMedia({video:{height:{min:480}}}).video.height.min,480);
  for (const group of [false,true]) for (const saving of [false,true]) {
    const pages=await Promise.all(Array.from({length:group?3:2},()=>phone(group)));
    await connect(pages,group,saving);
    await check(pages,group);
    await Promise.all(pages.map(p=>p.close()));
    console.log('Passed '+(group?'three-way':'one-to-one')+(saving?' reduced-data':' default')+' video on the packaged page. Full-screen, touch drag, minimise, remote frames while minimised, restore, keyboard, rotation, insets, capture continuity, camera off and hang-up.');
  }
  for (const group of [false,true]) {
    const pages=await Promise.all(Array.from({length:group?3:2},()=>phone(group)));
    await connect(pages,group,true,true);
    const page = pages[0];
    if (group) await command(page,{op:'editMask'});
    else await page.evaluate(()=>window.callMask(true));
    await page.locator('#mask-editor video').waitFor({state:'visible'});
    const mask = label=>page.getByRole('button',{name:label,exact:true}).click();
    const open = async ()=>{
      if (group) await command(page,{op:'editMask'});
      else await page.evaluate(()=>window.callMask(true));
      await page.locator('#mask-editor video').waitFor({state:'visible'});
    };
    const checkBlack = whole=>page.waitForFunction(whole=>{
      const v=document.querySelector('#self-view video');
      const ctx=document.createElement('canvas').getContext('2d');
      ctx.drawImage(v,0,0,100,100);
      const centre=ctx.getImageData(42,42,16,16).data;
      const all=ctx.getImageData(0,0,100,100).data;
      const black=values=>values.every((val,i)=>i%4===3||val<10);
      return window.scans>2 && black(centre) && black(all)===whole;
    },whole);
    await mask('Follow');
    const bounds = await page.locator('#mask-editor canvas').boundingBox();
    await page.mouse.move(bounds.x+bounds.width*.1,bounds.y+bounds.height*.2);
    await page.mouse.down();
    await page.mouse.move(bounds.x+bounds.width*.4,bounds.y+bounds.height*.7,{steps:5});
    await page.mouse.up();
    await mask('Solid cover');
    await checkBlack(false);
    assert.equal(await page.evaluate(()=>window.mode.length===1 && Math.abs(window.mode[0][1]-.2)<.025),true);
    await page.evaluate(()=>{window.missing=true;});
    await checkBlack(true);
    await open();
    await page.evaluate(()=>{window.missing=false;});
    await mask('Faces');
    await mask('Solid cover');
    await checkBlack(false);
    assert.equal(await page.evaluate(()=>window.mode),'faces');
    await page.evaluate(()=>{window.missing=true;});
    await checkBlack(true);
    await open();
    await page.getByRole('button',{name:'Whole frame'}).click();
    await page.getByRole('button',{name:'Solid cover'}).click();
    await page.waitForFunction(()=>{
      const v=document.querySelector('#self-view video');
      const ctx=document.createElement('canvas').getContext('2d');
      ctx.drawImage(v,0,0,60,60);
      return ctx.getImageData(0,0,60,60).data.every((value,i)=>i%4===3 || value===0);
    });
    for (const p of pages) {
      assert.equal(await p.evaluate(()=>Boolean(window.failed)),false);
      if (group) await command(p,{op:'stop'}); else await p.evaluate(()=>window.callStop());
      await p.waitForFunction(()=>window.cameras.concat(window.cameraSubmissions).every(t=>t.readyState==='ended'));
      await p.close();
    }
    console.log('Passed '+(group?'three-way':'direct')+' call with camera masked before negotiation, editable cover and voice effect.');
  }
  await checkConferenceProtection(browser,assets);
  assert.deepEqual(errors,[]);
} finally {
  await browser.close();
}
