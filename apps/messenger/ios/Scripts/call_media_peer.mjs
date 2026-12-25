// SPDX-License-Identifier: AGPL-3.0-only
// CI-only Android WebRTC counterpart for CallMediaPeerTests. Start after
// prepare.py has verified and staged Android assets in build/Resources.
// CHROME_EXECUTABLE=... node apps/messenger/ios/Scripts/call_media_peer.mjs
import assert from 'node:assert/strict';
import {readFile,mkdtemp,writeFile,rm} from 'node:fs/promises';
import {execFileSync} from 'node:child_process';
import {connect} from 'node:net';
import {randomBytes} from 'node:crypto';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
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

const browser = await launch();

async function peer(socket) {
  socket.setTimeout(80_000,()=>socket.destroy());
  socket.on('error',()=>socket.destroy());
  const context = await browser.newContext({serviceWorkers:'block',permissions:['camera','microphone']});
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
    let started=false, count=0;
    await page.addInitScript(() => {
      window.sample = {signals:[],status:'waiting',failed:false};
      window.MessengerCall = {
        ready(){ window.sample.ready=true; },
        send(value){ window.sample.signals.push(value); },
        status(value){ window.sample.status=value; },
        failure(){ window.sample.failed=true; },
        cameraUnavailable(){ window.sample.failed=true; },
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
        assert.ok(Array.isArray(message.keys) && message.keys.length===2 &&
          message.keys.every(k=>typeof k==='string' && /^[\w-]{43}$/.test(k)));
        started=true;
        await page.evaluate(({caller,video,keys})=> {
          window.callStart(caller,video,false,null,false,video,false,false,false,keys,'Original',false);
        },message);
        socket.write('{"ok":true}\n');
      } else if (message.op==='exchange') {
        assert.ok(started && Array.isArray(message.signals) && message.signals.length<=3);
        const packets = message.signals.map(text=>{
          assert.ok(typeof text==='string' && text.length<=70_000);
          const event = JSON.parse(text);
          assert.ok(['offer','answer','accept'].includes(event.type));
          return event;
        });
        const state = await page.evaluate(async events=>{
          for (const packet of events) window.callReceive(packet);
          const received = await window.vxSample();
          return {ok:!window.sample.failed,signals:window.sample.signals.splice(0),
            connected:window.sample.status==='connected',...received};
        },packets);
        socket.write(JSON.stringify(state)+'\n');
      } else if (started && message.op==='finish') {
        await page.evaluate(()=>{window.callStop();window.vxDisposeSample();});
        socket.end('{"ok":true}\n');
        console.log('PASS paired call test');
        break;
      } else { throw Error(); }
    }
  } finally {
    await context.close();
  }
}

const server = createServer(socket=>{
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
    await browser.close();
    process.exit(0);
  });
} else {
  try { await checkMedia(); }
  finally { server.close(); await browser.close(); }
}

// Optional preflight for development machines. Render the *actual* Swift page
// and exercise its ScriptTransform API in a second browser process. This is
// additional coverage, separate from the two iOS Simulator WKWebView tests.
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
      ['-swift-version','5','-parse-as-library',...sources,input,'-o',output],{stdio:'inherit'});
    return execFileSync(output,[fileURLToPath(root)],{encoding:'utf8'});
  } finally {
    await rm(directory,{recursive:true,force:true});
  }
}

async function checkMedia() {
  const document = await render(), mobile = await launch();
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
    for (const [caller,video] of [[true,false],[false,true],[false,false],[true,true]]) {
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
      try {
        const keys = [0,1].map(()=>randomBytes(32).toString('base64url'));
        await invoke({op:'start',caller:!caller,video,keys:keys.slice().reverse()});
        await call.evaluate(({caller,video,keys})=>{
          window.callStart(caller,video,false,null,false,video,false,false,false,keys,video?'Lower':'Original',video);
        },{caller,video,keys});
        let signals=[], stable=0;
        const deadline=Date.now()+55_000;
        while (Date.now()<deadline) {
          const local=await call.evaluate(async signals=>{
            for (const data of signals) window.callReceive(JSON.parse(data));
            return {...await window.vxSample(),connected:info.status==='connected',failed:info.failed,
              signals:info.signals.splice(0)};
          },signals);
          assert.ok(!local.failed,'Swift call page stopped');
          const remote=await invoke({op:'exchange',signals:local.signals});
          signals=remote.signals;
          const sound=local.connected && remote.connected && local.audio && remote.audio;
          const frames=!video || (local.frames>=3 && remote.frames>=3 && local.transformed);
          if (sound && frames) {
            if (++stable===3) break;
          } else { stable=0; }
          await new Promise(resolve=>setTimeout(resolve,220));
        }
        assert.equal(stable,3,'No bidirectional audio/video before timeout');
        await invoke({op:'finish'});
        await call.evaluate(()=>{window.vxClose();window.vxDisposeSample();});
      } finally { client.destroy(); await call.context().close(); }
    }
    console.log('PASS Chromium ScriptTransform and Android streams, both roles for voice and protected video');
  } finally {
    await mobile.close();
  }
}
