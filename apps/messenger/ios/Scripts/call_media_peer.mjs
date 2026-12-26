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
import {delimiter,join,isAbsolute} from 'node:path';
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
  const proc = spawn(cmd[0],[...cmd.slice(1),'media'],{stdio:['pipe','pipe','ignore'],timeout:100_000});
  const replies = createInterface({input:proc.stdout,crlfDelay:Infinity})[Symbol.asyncIterator]();
  proc.on('error',()=>proc.stdout.destroy());
  proc.stdin.on('error',()=>proc.stdout.destroy());
  async function request(data) {
    const timer = setTimeout(()=>proc.kill('SIGKILL'),typeof data.caller==='boolean' ? 25_000 : 15_000);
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

// A simulator without host-candidate mDNS needs a real local ICE route.
// Only accept the two distinct, short-lived credentials from the disposable
// loopback fixture. Never log its contents or silently fall back to direct.
async function localRelays() {
  const path=process.env.MESSENGER_LOCAL_TURN_FIXTURE;
  if (path===undefined) return [null,null];
  try {
    if (!isAbsolute(path)) throw Error();
    const pair=JSON.parse(await readFile(path,'utf8'));
    if (!Array.isArray(pair) || pair.length!==2) throw Error();
    const clean=pair.map(({urls,username,credential})=>{
      if (!Array.isArray(urls) || urls.length!==1 || typeof urls[0]!=='string') throw Error();
      const match=/^turn:127\.0\.0\.1:([1-9]\d{0,4})\?transport=udp$/.exec(urls[0]);
      if (!match || Number(match[1])>65535 || typeof username!=='string' ||
          !/^\d{10}:[\da-f]{16}$/.test(username) || Number(username.split(':')[0])<=Date.now()/1000 ||
          typeof credential!=='string' || !/^[A-Za-z0-9+/]{27}=$/.test(credential)) throw Error();
      return {urls,username,credential};
    });
    if (clean[0].urls[0]!==clean[1].urls[0] || clean[0].username===clean[1].username) throw Error();
    return clean;
  } catch {
    throw Error('Invalid disposable loopback TURN fixture');
  }
}
const [androidRelay,iosRelay]=await localRelays();
const startup=setTimeout(()=>{console.error('Media peer startup timed out');process.exit(1);},130_000);
const browser = await launch();

async function peer(socket) {
  socket.setTimeout(80_000,()=>socket.destroy());
  socket.on('error',()=>socket.destroy());
  socket.phase='context';
  const context = await browser.newContext({serviceWorkers:'block',permissions:['camera','microphone']});
  let android;
  // Both script and index responses come from verified files in memory.
  // No external ICE services, remote resources or real account credentials.
  try {
    await context.route('**/*',async route => {
      const url = new URL(route.request().url());
      if (url.origin !== 'https://call.invalid' || !assets.has(url.pathname)) return route.abort();
      await route.fulfill({status:200,contentType:url.pathname==='/'?'text/html':'text/javascript',
        body:assets.get(url.pathname)});
    });
    const page = await context.newPage();
    let started=false, count=0;
    await page.addInitScript(() => {
      window.sample = {signals:[],status:'waiting',failed:false};
      window.MessengerCall = {
        ready(){ window.sample.ready=true; },
        send(value){ window.sample.signals.push(value); },
        status(value){ window.sample.status=value; },
        failure(reason){
          const known=['network','route','protection','voice','media','negotiation'];
          window.sample.failed=known.includes(reason)?reason:'other';
        },
        cameraUnavailable(){ window.sample.failed='cameraOff'; },
        canCaptureCamera(){ return true; },
        playbackPaused(){}, callActivity(){}, voiceChanged(){}, toggleVideoControls(){}
      };
    });
    socket.phase='page';
    await page.goto('https://call.invalid/',{timeout:25_000});
    socket.phase='generator';
    assert.ok(await page.evaluate(()=>window.sample?.ready));
    assert.ok(await page.evaluate(generator));
    socket.phase='request';
    for await (const line of createInterface({input:socket,crlfDelay:Infinity})) {
      assert.ok(line.length<=260_000 && ++count<=315);
      const message = JSON.parse(line);
      if (message.op==='start') {
        assert.ok(!started && typeof message.caller==='boolean' && typeof message.video==='boolean');
        socket.phase='codec';
        android=codec(true);
        const {keys,invite}=await android.start(message);
        assert.ok(Array.isArray(keys) && keys.length===2 &&
          keys.every(k=>typeof k==='string' && /^[\w-]{43}$/.test(k)));
        started=true;
        socket.phase='start';
        await page.evaluate(({caller,video,keys,relay})=> {
          if (!window.vxSetRoute(relay)) throw Error();
          window.callStart(caller,video,false,relay,!!relay,video,false,false,false,keys,'Original',false);
        },{caller:message.caller,video:message.video,keys,relay:androidRelay});
        socket.write(JSON.stringify({ok:true,invite:message.caller?invite:undefined,relay:iosRelay??undefined})+'\n');
      } else if (message.op==='exchange') {
        assert.ok(started && Array.isArray(message.signals) && message.signals.length<=3);
        socket.phase='open';
        const packets = (await android.open(message.signals)).map(text=>{
          assert.ok(typeof text==='string' && text.length<=70_000);
          const event = JSON.parse(text);
          assert.ok(['offer','answer','accept'].includes(event.type));
          return event;
        });
        socket.phase='sample';
        const state = await page.evaluate(async events=>{
          for (const packet of events) window.callReceive(packet);
          const received = await window.vxSample();
          return {ok:!window.sample.failed,reason:window.sample.failed||undefined,signals:window.sample.signals.splice(0),
            connected:window.sample.status==='connected',...received};
        },packets);
        if (!state.ok) console.error('Android media stopped. '+state.reason);
        socket.phase='seal';
        state.signals=await android.seal(state.signals);
        socket.write(JSON.stringify(state)+'\n');
      } else if (started && message.op==='finish') {
        socket.phase='finish';
        assert.equal(await page.evaluate(async()=>{window.callStop();return await window.vxDisposeSample();}),true);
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
  peer(socket).catch(()=>{
    socket.end('{"ok":false}\n');
    console.error('Synthetic media exchange failed at '+(socket.phase||'socket'));
  });
});
server.maxConnections=2;
const selfTest = process.argv[2] === '--self-test';
await new Promise((resolve,reject) =>
  server.once('error',reject).listen(selfTest ? 0 : 39742,'127.0.0.1',resolve));
// Prime the actual browser, Kotlin process, page and socket path before
// XCTest. Discard this invitation and close the context without a media
// exchange. Each measured call still creates a fresh peer and keys.
async function warmup() {
  const socket=connect(server.address().port,'127.0.0.1');
  socket.setTimeout(75_000,()=>socket.destroy());
  try {
    const lines=createInterface({input:socket,crlfDelay:Infinity});
    socket.write(JSON.stringify({op:'start',caller:true,video:false})+'\n');
    const reply=await lines[Symbol.asyncIterator]().next();
    if (reply.done || JSON.parse(reply.value).ok!==true) throw Error();
    socket.end();
  } finally { socket.destroy(); }
}
try { await warmup(); }
catch { console.error('Disposable media preflight failed');process.exit(1); }
clearTimeout(startup);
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

async function checkMedia() {
  const document = await render(), mobile = await launch();
  try {
    async function page(withTracks=true) {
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
      if (withTracks) assert.ok(await call.evaluate(generator));
      return call;
    }
    const startup = tests.split('private static let delayedStartup = #"""')[1].split('"""#')[0].trim();
    const cold = await page(false);
    try {
      assert.equal(await cold.evaluate(startup),true);
      assert.equal(await cold.evaluate(()=>!info.failed && !info.signals.length),true);
    } finally { await cold.context().close(); }
    console.log('PASS late worker acknowledgement and bounded startup failure before capture');
    for (const camera of [false,true]) {
      const call = await page();
      await call.evaluate(camera=>window.vxPreview(camera,'Lower',camera),camera);
      await call.waitForFunction(camera=>{
        if (info.failed) throw Error('Local preview stopped unexpectedly');
        if (!camera) return info.preview==='done';
        const element=document.getElementById('preview');
        return info.preview==='camera' && element.videoWidth>0 && element.currentTime>0;
      },camera,{timeout:15_000});
      assert.ok(await call.evaluate(async()=>{
        const local = !info.signals.length && window.vxLocalOnly();
        window.vxClose();
        return await window.vxDisposeSample() && local;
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
        const outbound = caller ? await swift.start({caller,video}) : null;
        const response = await invoke({op:'start',caller:!caller,video,invite:outbound?.invite});
        const {keys} = outbound ?? await swift.start({caller,video,invite:response.invite});
        await call.evaluate(({caller,video,keys,receiveOnly,relay})=>{
          if (!window.vxSetRoute(relay)) throw Error();
          const camera=video && !receiveOnly;
          window.callStart(caller,video,false,relay,!!relay,camera,receiveOnly,false,false,keys,video?'Lower':'Original',camera);
        },{caller,video,keys,receiveOnly,relay:response.relay??null});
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
        assert.equal(await call.evaluate(async()=>{window.vxClose();return await window.vxDisposeSample();}),true);
      } finally { swift.close(); client.destroy(); await call.context().close(); }
    }
    console.log('PASS Chromium ScriptTransform and Android streams with Swift and Kotlin encrypted signalling, both roles for voice and protected video');
    console.log('PASS camera-free video answer stayed receive-only');
    console.log('PASS voice change and full-screen control, continuing bidirectional packets and decoded frames');
  } finally {
    await mobile.close();
  }
}
