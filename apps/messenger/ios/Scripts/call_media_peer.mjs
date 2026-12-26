// SPDX-License-Identifier: AGPL-3.0-only
// CI-only Android WebRTC counterpart for CallMediaPeerTests. Start after
// prepare.py has staged Android assets and call_interop.py has tested
// and saved both host codecs in build/interop.
// CHROME_EXECUTABLE=... node apps/messenger/ios/Scripts/call_media_peer.mjs
import assert from 'node:assert/strict';
import {readFile,mkdtemp,writeFile,rm} from 'node:fs/promises';
import {execFileSync,spawn} from 'node:child_process';
import {connect} from 'node:net';
import {tmpdir} from 'node:os';
import {delimiter,join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {createServer} from 'node:net';
import {createInterface} from 'node:readline';
import {chromium} from 'playwright';

const tests = await readFile(new URL('../Tests/Calls/CallMediaPeerTests.swift',import.meta.url),'utf8');
const generator = tests.split('private static let generator = #"""')[1].split('"""#')[0].trim();
assert.ok(generator.startsWith('(() => {') && generator.endsWith('})()'));
const root = new URL('../build/Resources/messenger-call/',import.meta.url);
const assets = new Map();
for (const name of ['index.html','media-library.js','media.js','voice-worklet-source.js',
  'voice-chain.js','camera-mask.js','controls.js','client.js']) {
  assets.set(name === 'index.html' ? '/' : '/' + name, await readFile(new URL(name,root)));
}
const launch = () => chromium.launch({
  executablePath:process.env.CHROME_EXECUTABLE || undefined,
  headless:true,
  args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--allow-loopback-in-peer-connection','--autoplay-policy=no-user-gesture-required','--disable-background-networking',
    '--disable-component-update','--disable-sync','--no-first-run']
});

// Use the exact codecs compiled and checked by call_interop.py. Neither
// Chromium page gets the invitation secret. Only the media keys enter JS.
function codec(android) {
  const bin = fileURLToPath(new URL('../build/interop/',import.meta.url));
  const jars = ['android','json','stdlib'].map(name=>join(bin,'call-'+name+'.jar')).join(delimiter);
  const cmd = android ? ['java','-classpath',jars,'com.vellivex.messenger.PeerKt'] : [join(bin,'call-swift')];
  const proc = spawn(cmd[0],[...cmd.slice(1),'media'],{stdio:['pipe','pipe','ignore'],timeout:80000});
  const replies = createInterface({input:proc.stdout,crlfDelay:Infinity})[Symbol.asyncIterator]();
  proc.on('error',()=>proc.stdout.destroy());
  proc.stdin.on('error',()=>proc.stdout.destroy());
  async function request(data) {
    const timer = setTimeout(()=>proc.kill('SIGKILL'),15_000);
    try {
      proc.stdin.write(JSON.stringify(data)+'\n');
      const answer = await replies.next();
      assert.ok(!answer.done,'Call signalling codec stopped or timed out');
      return JSON.parse(answer.value);
    } finally {
      clearTimeout(timer);
    }
  }
  async function processMessages(op,signals) {
    const result=[];
    for (const signal of signals) {
      const reply=await request({[op]:signal});
      assert.ok(typeof reply.result==='string');
      result.push(reply.result);
    }
    return result;
  }
  return {start:request,open:signals=>processMessages('open',signals),
    seal:signals=>processMessages('seal',signals),close:()=>proc.stdin.end()};
}

const browser = await launch();

async function peer(socket) {
  socket.setTimeout(80_000,()=>socket.destroy());
  socket.on('error',()=>socket.destroy());
  const context = await browser.newContext({serviceWorkers:'block',permissions:['camera','microphone']});
  let android;
  // Both script and index responses come from verified files in memory.
  // No remote resources, STUN, TURN or account credentials enter the page.
  try {
    await context.route('**/*',async route => {
      const url = new URL(route.request().url());
      if (url.origin !== 'https://call.invalid' || !assets.has(url.pathname)) return route.abort();
      await route.fulfill({status:200,contentType:url.pathname==='/'?'text/html':'text/javascript',
        body:assets.get(url.pathname)});
    });
    const page = await context.newPage();
    let started=false, count=0, lastSignal='none', startedAt=0;
    const mark=(direction,type)=>{
      if (['accept','offer','answer'].includes(type)) lastSignal=direction+'-'+type;
    };
    await page.addInitScript(() => {
      window.sample = {signals:[],status:'waiting',failed:false};
      window.MessengerCall = {
        ready(){ window.sample.ready=true; },
        send(value){ window.sample.signals.push(value); },
        status(value){ window.sample.status=value; },
        failure(value){
          window.sample.failed=true;
          const allowed=['media','negotiation','network','protection','voice','route','background','preview'];
          window.sample.failure=allowed.find(item=>item===value) || 'other';
        },
        cameraUnavailable(){ window.sample.failed=true; window.sample.failure='camera'; },
        canCaptureCamera(){ return true; },
        playbackPaused(){}, callActivity(){}, voiceChanged(){}, toggleVideoControls(){}
      };
    });
    await page.goto('https://call.invalid/',{timeout:10_000});
    assert.ok(await page.evaluate(()=>window.sample?.ready));
    assert.ok(await page.evaluate(generator));
    for await (const line of createInterface({input:socket,crlfDelay:Infinity})) {
      assert.ok(line.length<=260_000 && ++count<=315);
      const message = JSON.parse(line);
      if (message.op==='start') {
        assert.ok(!started && typeof message.caller==='boolean' && typeof message.video==='boolean');
        android=codec(true);
        const {keys,invite}=await android.start(message);
        assert.ok(Array.isArray(keys) && keys.length===2 &&
          keys.every(k=>typeof k==='string' && /^[\w-]{43}$/.test(k)));
        started=true;
        startedAt=performance.now();
        await page.evaluate(({caller,video,keys})=> {
          window.callStart(caller,video,false,null,false,video,false,false,false,keys,'Original',false);
        },{caller:message.caller,video:message.video,keys});
        socket.write(JSON.stringify({ok:true,invite:message.caller?invite:undefined})+'\n');
      } else if (message.op==='exchange') {
        assert.ok(started && Array.isArray(message.signals) && message.signals.length<=3);
        const packets = (await android.open(message.signals)).map(text=>{
          assert.ok(typeof text==='string' && text.length<=70_000);
          const event = JSON.parse(text);
          assert.ok(['offer','answer','accept'].includes(event.type));
          mark('in',event.type);
          return event;
        });
        const state = await page.evaluate(async events=>{
          for (const packet of events) window.callReceive(packet);
          const received = await window.vxSample();
          return {ok:!window.sample.failed,reason:window.sample.failure,signals:window.sample.signals.splice(0),
            connected:window.sample.status==='connected',...received};
        },packets);
        if (!state.ok) {
          // Public diagnostic output is limited to fixed categories even if
          // the browser misbehaves. Never forward a page error or a signal.
          const reasons=['media','negotiation','network','protection','voice','route','background','preview','camera'];
          const reason=reasons.find(item=>item===state.reason) || 'other';
          // Closed labels only. Never print raw signals, codec output or device data.
          const elapsed=performance.now()-startedAt;
          const bucket=elapsed<5000?'under-5':elapsed<35000?'5-to-35':'35-plus';
          console.error('Synthetic counterpart stopped at '+reason+' last='+lastSignal+' elapsed='+bucket);
          socket.write('{"ok":false}\n');
          break;
        }
        delete state.reason;
        for (const text of state.signals) mark('out',JSON.parse(text).type);
        state.signals=await android.seal(state.signals);
        socket.write(JSON.stringify(state)+'\n');
      } else if (started && message.op==='finish') {
        await page.evaluate(()=>{window.callStop();window.vxDisposeSample();});
        socket.end('{"ok":true}\n');
        console.log('PASS paired call test');
        break;
      } else { throw Error(); }
    }
  } finally {
    android?.close();
    await context.close();
  }
}

const liveSockets = new Set();
const server = createServer(socket=>{
  liveSockets.add(socket);
  socket.once('close',()=>liveSockets.delete(socket));
  peer(socket).catch(()=>{socket.end('{"ok":false}\n');console.error('Synthetic media exchange failed');});
});
server.maxConnections=2;
const selfTest = process.argv[2] === '--self-test';
await new Promise((resolve,reject) =>
  server.once('error',reject).listen(selfTest ? 0 : 39742,'127.0.0.1',resolve));
if (!selfTest) {
  console.log('READY');
  for (const event of ['SIGTERM','SIGINT']) process.on(event,async()=>{
    server.close();
    for (const socket of liveSockets) socket.destroy();
    // A blocked Playwright operation must not hold the runner cleanup trap.
    setTimeout(()=>process.exit(1),10_000).unref();
    await browser.close();
    process.exit(0);
  });
} else {
  // The per-call clock cannot fire inside a suspended browser evaluation.
  const watchdog=setTimeout(()=>{console.error('Call media preflight timed out');process.exit(1);},420_000);
  try { await checkMedia(); }
  finally {
    server.close();
    for (const socket of liveSockets) socket.destroy();
    await browser.close();
    clearTimeout(watchdog);
  }
}

// Optional preflight for development machines. Render the *actual* Swift page
// and exercise its ScriptTransform API in a second browser process. This is
// additional coverage, separate from the iOS Simulator WKWebView tests.
async function render() {
  const directory = await mkdtemp(join(tmpdir(),'vx-frames-'));
  try {
    const input = join(directory,'Render.swift'), output = join(directory,'render');
    await writeFile(input,[
      'import Foundation',
      '@main struct TestPage {',
      '  static func main() throws {',
      '    let folder = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)',
      '    print(try CallPage.render(folder))',
      '  }',
      '}'
    ].join('\n'));
    const sources = ['CallWire','CallPage'].map(name=>
      fileURLToPath(new URL('../Sources/Calls/'+name+'.swift',import.meta.url)));
    execFileSync(process.env.SWIFTC || 'swiftc',
      ['-swift-version','5','-parse-as-library',...sources,input,'-o',output],{stdio:'inherit',timeout:90_000,killSignal:'SIGKILL'});
    return execFileSync(output,[fileURLToPath(root)],{encoding:'utf8',timeout:15_000,killSignal:'SIGKILL'});
  } finally {
    await rm(directory,{recursive:true,force:true});
  }
}

// Exercise the exact Swift-adapted script without real devices, service calls
// or timers. No tracks can be created by the fake worker. The media tests
// below separately require live, bidirectional encrypted frames.
async function checkWorkerDeadlines(document) {
  const {runInNewContext} = await import('node:vm');
  const {webcrypto} = await import('node:crypto');
  const bridge = [...document.matchAll(/<script nonce="[^"]+">([\s\S]*?)<\/script>/g)]
    .map(x => x[1]).find(x=>x.includes('window.vxProbeWorker ='));
  assert.ok(bridge);
  for (const mode of ['ok','hidden','overBudget','timeout','late','workerError','messageError','clone','closed','wrong','malformed','reentry']) {
    let now=0, alarm, worker, ended=0, revoked=0, posted=0;
    const window={};
    const runtime = {
      window, crypto:webcrypto, Blob, performance:{now:()=>now},
      document:{hidden:mode==='hidden', addEventListener(){}, getElementById:()=>({})},
      URL:{createObjectURL:()=>'blob:test',revokeObjectURL:()=>revoked++},
      setTimeout(fn,delay) { alarm={fn,due:now+delay}; return alarm; },
      clearTimeout(handle) { if (handle===alarm) alarm=null; },
      Worker:class {
        constructor() { worker=this; }
        postMessage(key) {
          assert.equal(key.type,'secret');
          assert.equal(key.extractable,false);
          assert.equal(key.algorithm.name,'HKDF');
          posted++;
          if (mode==='clone') throw Error();
        }
        terminate() { ended++; }
      }
    };
    runInNewContext(bridge,runtime);
    window.vxSupported=()=>true;
    const result=window.vxProbeWorker(mode==='overBudget'?45001:100);
    if (mode==='overBudget'||mode==='hidden') {
      assert.equal(await result,false);
      assert.equal(worker,undefined);
      continue;
    }
    if (mode==='reentry') assert.equal(await window.vxProbeWorker(100),false);
    if (mode==='closed') window.vxClose();
    else {
      for (let n=0;n<100 && !posted;n++) await new Promise(resolve=>setImmediate(resolve));
      assert.equal(posted,1);
      if (mode==='timeout') alarm.fn();
      else if (mode==='workerError') worker.onerror();
      else if (mode==='messageError') worker.onmessageerror();
      else if (mode!=='clone') {
        if (mode==='late') now=alarm.due;
        worker.onmessage({data:mode==='wrong'?false:mode==='malformed'?'yes':true});
      }
    }
    assert.equal(await result,mode==='ok'||mode==='reentry');
    assert.equal(ended,1);
    assert.equal(revoked,1);
    assert.equal(alarm,null);
    worker.onmessage({data:true});
    assert.equal(ended,1);
  }
  console.log('PASS twelve worker readiness, closure and rejection checks');
  const scripts = [...document.matchAll(/<script nonce="[^"]+">([\s\S]*?)<\/script>/g)]
    .map(x => x[1]).filter(x => x.includes('window.VellivexMedia = async'));
  assert.equal(scripts.length,1);
  for (const mode of ['cold','noStart','noKeys','late','staleTimer','duplicate','early','oneKey','throw']) {
    let now=0, alarm, worker, ended=0, revoked=0, requested=0;
    const window = {VellivexFrameSource:'test', isSecureContext:true, vxSupported:()=>true};
    const runtime = {
      window, crypto:webcrypto, atob,btoa,Blob, performance:{now:()=>now},
      URL:{createObjectURL:()=>'blob:test',revokeObjectURL:()=>revoked++},
      setTimeout(fn,delay) { alarm={fn,due:now+delay}; return alarm; },
      clearTimeout(handle) { if (handle===alarm) alarm=null; },
      Worker:class {
        constructor() { worker=this; }
        postMessage(message) {
          if (message.kind==='setKey') {
            if (mode==='throw') throw Error('local worker unavailable');
            requested++;
          }
        }
        terminate() { ended++; }
      }
    };
    runInNewContext(scripts[0],runtime);
    const keys=[1,2].map(value=>Buffer.alloc(32,value).toString('base64url'));
    const result=window.VellivexMedia(keys,'local test',()=>assert.fail('Unexpected media failure'));
    for (let n=0;n<100 && !worker;n++) await new Promise(resolve=>setImmediate(resolve));
    assert.ok(worker);
    const emit=(kind,role) => worker.onmessage({data:{kind,data:{enabled:true,participantIdentity:role}}});
    assert.equal(alarm.due,15000);
    if (mode==='noStart') {
      now=alarm.due;
      alarm.fn();
    } else if (mode==='early') {
      emit('enable','send');
    } else {
      now=mode==='staleTimer'?100:13500;
      emit('initAck');
      if (mode!=='throw') {
        assert.equal(requested,2);
        assert.equal(alarm.due,Math.min(25000,now+20000));
        if (mode==='noKeys') {
          now=alarm.due;
          alarm.fn();
        } else {
          now=19000;
          emit('enable','send');
          if (mode==='oneKey') { now=alarm.due; alarm.fn(); }
          else {
            if (mode==='late' || mode==='staleTimer') now=alarm.due;
            emit('enable',mode==='duplicate'?'send':'receive');
          }
        }
      }
    }
    if (mode==='cold') {
      const media = await result;
      assert.equal(ended,0);
      media.close();
    } else await assert.rejects(result);
    assert.equal(ended,1);
    assert.equal(revoked,1);
    assert.equal(alarm,null);
  }
  console.log('PASS nine bounded worker and acknowledgement checks');
}

// Unit-test the shared sampler without producing any media evidence. A
// stats request always throws here. Live media still has to pass separately.
async function checkSampleReadiness() {
  const {runInNewContext}=await import('node:vm');
  const sentinel=new Error('stats requested');
  const page={navigator:{mediaDevices:{}},Worker:class {},RTCPeerConnection:class {
    addEventListener() {}
    async getStats() { throw sentinel; }
  }};
  page.window=page;
  assert.equal(runInNewContext(generator,page),true);
  const peer=new page.RTCPeerConnection({iceServers:[],iceTransportPolicy:'all'});
  for (const state of ['new','have-local-offer','have-remote-offer','stable','closed']) {
    for (const ice of ['new','checking','connected','completed','disconnected','failed','closed']) {
      peer.signalingState=state;
      peer.iceConnectionState=ice;
      if (state==='stable' && ['connected','completed'].includes(ice)) {
        await assert.rejects(page.vxSample(),error=>error===sentinel);
      } else {
        const waiting=await page.vxSample();
        assert.equal(waiting.audio,false);
        assert.equal(waiting.frames,0);
        assert.equal(waiting.packets,undefined);
      }
    }
  }
  console.log('PASS synthetic signalling and ICE readiness checks');
}

// Run the same generator in isolation with a controllable audio clock. No
// transport, incoming frames, media counters or test successes are simulated.
async function checkToneReadiness() {
  const {runInNewContext}=await import('node:vm');
  function fixture(modes) {
    const graphs=[];
    let now=0;
    class AudioContext {
      constructor() {
        this.mode=modes[graphs.length];
        this.state=this.mode==='interrupted'?'interrupted':'suspended';
        this.track={kind:'audio',readyState:'live',stop(){this.readyState='ended';}};
        graphs.push(this);
      }
      get currentTime() {
        return this.state==='running' && this.mode!=='frozen' ? now/1000 : 0;
      }
      createOscillator(){return {frequency:{},connect:x=>x,start(){},stop(){}};}
      createGain(){return {gain:{},connect:x=>x};}
      createMediaStreamDestination(){return {stream:{getAudioTracks:()=>[this.track]}};}
      resume() {
        if (this.mode==='rejected') return Promise.reject(Error());
        if (this.mode==='ended') this.track.stop();
        if (this.mode!=='pending' && this.mode!=='interrupted') this.state='running';
        if (['pending','delayed-promise','interrupted'].includes(this.mode)) return new Promise(()=>{});
        return Promise.resolve();
      }
      close(){this.state='closed';return Promise.resolve();}
    }
    const page={
      Worker:class {}, RTCPeerConnection:class {}, navigator:{mediaDevices:{}},
      AudioContext, clearInterval, document:{hidden:false}, performance:{now:()=>now},
      setTimeout(fn,ms){now+=ms;Promise.resolve().then(fn);},
      MediaStream:class {
        constructor(){this.tracks=[];}
        addTrack(t){this.tracks.push(t);}
        getTracks(){return this.tracks;}
      }
    };
    page.window=page;
    assert.equal(runInNewContext(generator,page),true);
    return {page,graphs,elapsed:()=>now};
  }
  for (const mode of ['running','delayed-promise','pending','rejected','interrupted','ended','frozen']) {
    const {page,graphs,elapsed}=fixture([mode,'running']);
    assert.equal(await page.vxPrepareTone(),true);
    assert.equal(graphs.length,['running','delayed-promise'].includes(mode)?1:2);
    if (graphs.length===2) {
      assert.equal(graphs[0].state,'closed');
      assert.equal(graphs[0].track.readyState,'ended');
    }
    assert.ok(elapsed()>0 && elapsed()<=8000);
    assert.equal(page.vxLocalOnly(),true);
    assert.equal(await page.vxPrepareTone(),false);
    const track=graphs.at(-1).track;
    const stream=await page.navigator.mediaDevices.getUserMedia({audio:true,video:false});
    assert.equal(stream.getTracks().length,1);
    assert.equal(stream.getTracks()[0],track);
    assert.equal((await page.vxSample()).capturedVideo,false);
    page.vxDisposeSample();
    assert.equal(track.readyState,'ended');
    assert.ok(graphs.every(g=>g.state==='closed'));
    assert.equal(await page.vxPrepareTone(),false);
  }
  for (const mode of ['pending','interrupted','frozen','rejected','ended']) {
    const {page,graphs,elapsed}=fixture([mode,mode]);
    assert.equal(await page.vxPrepareTone(),false);
    assert.equal(graphs.length,2);
    assert.ok(elapsed()<=8000 && graphs.every(g=>g.state==='closed' && g.track.readyState==='ended'));
  }
  for (const cancel of ['hide','dispose']) {
    const {page,graphs}=fixture(['pending','running']);
    const waiting=page.vxPrepareTone();
    if (cancel==='hide') page.document.hidden=true;
    else page.vxDisposeSample();
    assert.equal(await waiting,false);
    assert.equal(graphs.length,1);
    assert.equal(graphs[0].state,'closed');
  }
  const {page,graphs}=fixture(['running']);
  assert.equal(await page.vxPrepareTone(),true);
  graphs[0].track.stop();
  await assert.rejects(page.navigator.mediaDevices.getUserMedia({audio:true,video:false}));
  assert.equal(graphs.length,1);
  console.log('PASS synthetic audio clock, interruption, disposal and same-track handoff checks');
}

async function checkMedia() {
  await checkToneReadiness();
  await checkSampleReadiness();
  const document = await render();
  await checkWorkerDeadlines(document);
  const mobile = await launch();
  try {
    async function page() {
      const context = await mobile.newContext({permissions:['camera','microphone'],serviceWorkers:'block'});
      const call = await context.newPage();
      await call.route('**/*',route=>route.request().url()==='https://call.invalid/' ?
        route.fulfill({status:200,contentType:'text/html',body:document}) : route.abort());
      await call.addInitScript(()=>{
        const state = window.info = {signals:[],status:'waiting',ready:false,failed:false};
        window.webkit = {messageHandlers:{vxCall:{postMessage({kind,value}){
          if (kind==='send') state.signals.push(value);
          if (kind==='ready') state.ready=true;
          if (kind==='status') state.status=value;
          if (kind==='failure'||kind==='cameraOff') state.failed=true;
          if (kind==='preview') state.preview=value;
          if (kind==='voice') state.voice=value;
          if (kind==='toggleVideo') state.toggled=true;
        }}}};
      });
      await call.goto('https://call.invalid/');
      assert.ok(await call.evaluate(()=>window.info.ready && window.vxSupported()));
      assert.ok(await call.evaluate(generator));
      return call;
    }
    for (const camera of [false,true]) {
      const call = await page();
      await call.evaluate(camera=>window.vxPreview(camera,'Lower',camera),camera);
      await call.waitForFunction(camera=>{
        if (info.failed) throw Error('Local preview stopped unexpectedly');
        if (!camera) return info.preview==='done';
        const element=document.getElementById('preview');
        return info.preview==='camera' && element.videoWidth>0 && element.currentTime>0;
      },camera,{timeout:15_000});
      assert.ok(await call.evaluate(()=>{
        const local = !info.signals.length && window.vxLocalOnly();
        window.vxClose();
        window.vxDisposeSample();
        return local;
      }));
      await call.context().close();
    }
    console.log('PASS local-only camera blur and voice preview');
    for (const [caller,video,receiveOnly=false] of [[true,false],[false,true],[false,false],[true,true],[false,true,true]]) {
      const call = await page(), client = connect(server.address().port,'127.0.0.1');
      client.setTimeout(65_000,()=>client.destroy());
      const reader = createInterface({input:client,crlfDelay:Infinity})[Symbol.asyncIterator]();
      async function invoke(command) {
        client.write(JSON.stringify(command)+'\n');
        const line = await reader.next();
        assert.ok(!line.done);
        const reply = JSON.parse(line.value);
        assert.ok(reply.ok,'Android peer stopped');
        return reply;
      }
      const swift=codec(false);
      try {
        assert.ok(await call.evaluate(async () => {
          const ok = await window.vxProbeWorker(12000);
          return ok && await window.vxPrepareTone() && window.vxLocalOnly() && !window.info.signals.length;
        }));
        const outbound = caller ? await swift.start({caller,video}) : null;
        const response = await invoke({op:'start',caller:!caller,video,invite:outbound?.invite});
        const {keys} = outbound ?? await swift.start({caller,video,invite:response.invite});
        await call.evaluate(({caller,video,keys,receiveOnly})=>{
          const camera=video && !receiveOnly;
          window.callStart(caller,video,false,null,false,camera,receiveOnly,false,false,keys,video?'Lower':'Original',camera);
        },{caller,video,keys,receiveOnly});
        let signals=[], stable=0, challenged=false, switching=false;
        let before={local:0,remote:0,picture:0,sent:0};
        const deadline=Date.now()+55_000;
        while (Date.now()<deadline) {
          const local=await call.evaluate(async signals=>{
            for (const data of signals) window.callReceive(JSON.parse(data));
            return {...await window.vxSample(),connected:info.status==='connected',failed:info.failed,
              voice:info.voice,toggled:info.toggled,signals:info.signals.splice(0)};
          },signals);
          assert.ok(!local.failed,'Swift call page stopped');
          const remote=await invoke({op:'exchange',signals:await swift.seal(local.signals)});
          signals=await swift.open(remote.signals);
          const sound=local.connected && remote.connected && local.audio && remote.audio;
          if (receiveOnly && sound) {
            assert.equal(local.capturedVideo,false);
            assert.equal(remote.frames,0);
            if (!challenged) {
              challenged=true;
              // Verify the receive-only choice survives even a subsequent UI request.
              await call.evaluate(()=>{window.callCamera(true);window.callSwitchCamera();window.callMask(true);});
            }
          }
          const frames=!video || (local.frames>=3 && (receiveOnly || (remote.frames>=3 && local.transformed)));
          if (sound && frames && !switching) {
            switching=true;
            await call.evaluate(video=>{
              if (video) document.getElementById('picture').click();
              window.callVoice('Bright');
            },video);
          }
          if (sound && frames && local.voice==='Bright' && local.processedAudio) {
            if (video) assert.ok(local.toggled,'Video did not signal the full-screen control');
            if (local.packets>before.local && remote.packets>before.remote &&
              (!video || (local.frames>before.picture && (receiveOnly || remote.frames>before.sent)))) {
              before={local:local.packets,remote:remote.packets,picture:local.frames,sent:remote.frames};
              if (++stable===3) break;
            }
          } else { stable=0; }
          await new Promise(resolve=>setTimeout(resolve,220));
        }
        assert.equal(stable,3,'No bidirectional audio/video before timeout');
        if (receiveOnly) assert.ok(challenged);
        await invoke({op:'finish'});
        await call.evaluate(()=>{window.vxClose();window.vxDisposeSample();});
      } finally { swift.close(); client.destroy(); await call.context().close(); }
    }
    console.log('PASS Chromium ScriptTransform and Android streams with Swift and Kotlin encrypted signalling, both roles for voice and protected video');
    console.log('PASS camera-free video answer stayed receive-only');
    console.log('PASS voice change and full-screen control, continuing bidirectional packets and decoded frames');
  } finally {
    await mobile.close();
  }
}
