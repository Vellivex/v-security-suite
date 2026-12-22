// Run only inside the synthetic loopback fixture created by test-messenger-turn-relay.mjs.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createServer} from 'node:http';
import {chromium} from 'playwright';
const [relay, second] = JSON.parse(await readFile(process.env.MESSENGER_LOCAL_TURN_FIXTURE, 'utf8'));
assert.equal(relay.urls.length,1);
assert.match(relay.urls[0], /^turn:127\.0\.0\.1:\d+\?transport=udp$/);
const base = new URL('../apps/messenger/android/app/src/main/assets/messenger-check/',import.meta.url);
const html = await readFile(new URL('index.html', base));
const js = await readFile(new URL('probe.js', base));
const server = createServer((req,res) => {
  if (req.url === '/') { res.writeHead(200,{'Content-Type':'text/html'}); res.end(html); }
  else if (req.url === '/probe.js') { res.writeHead(200,{'Content-Type':'application/javascript'}); res.end(js); }
  else { res.writeHead(404); res.end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1',resolve));
let browser;
try {
  browser = await chromium.launch({executablePath:process.env.CHROME_EXECUTABLE,
    args:['--allow-loopback-in-peer-connection','--autoplay-policy=no-user-gesture-required']});
  const origin='http://127.0.0.1:'+server.address().port;
  for (const [mode, data] of [
    ['passed', relay],
    ['passed', {...second, urls:[relay.urls[0].replace('transport=udp','transport=tcp')]}],
    ['cancelled', relay],
    ['no-relay', null]
  ]) {
    const page=await browser.newPage();
    const requests=[], errors=[];
    page.on('request',r=>requests.push(r.url()));
    page.on('pageerror',e=>errors.push(e.name));
    await page.addInitScript(()=>{
      window.checks = {devices:0,peers:[]};
      navigator.mediaDevices.getUserMedia = () => { window.checks.devices++; throw Error('No capture'); };
      const Base = window.RTCPeerConnection;
      window.RTCPeerConnection = class extends Base {
        constructor(config) {
          if (config.iceTransportPolicy!=='relay' || config.iceServers.length!==1 ||
              !config.iceServers[0].urls.every(u=>u.startsWith('turn:127.0.0.1:'))) throw Error('No direct route');
          super(config); window.checks.peers.push(this);
        }
      };
    });
    await page.goto(origin+'/');
    await page.evaluate(data=>window.relayProbe.start(data), data);
    if(mode==='cancelled') {
      await page.waitForFunction(()=>window.checks.peers.length===2);
      await page.evaluate(()=>window.relayProbe.stop());
    }
    await page.waitForFunction(()=>['passed','cancelled','unavailable','no-relay','no-route','no-audio'].includes(window.relayProbe.status()),null,{timeout:18000});
    const result=await page.evaluate(()=>({state:window.relayProbe.status(),devices:window.checks.devices,
      peers:window.checks.peers.map(p=>p.signalingState),player:document.querySelectorAll('audio,video').length}));
    assert.equal(result.state,mode);
    assert.deepEqual(result.peers,mode==='no-relay'?[]:['closed','closed']);
    assert.equal(result.devices,0);
    assert.equal(result.player,0);
    assert.deepEqual(errors,[]);
    assert.ok(requests.every(u=>u===origin+'/'||u===origin+'/probe.js'));
    await page.close();
    console.log('Relay audio check:',mode,data?.urls[0].split('transport=')[1] || 'no settings');
  }
} finally {
  if(browser)await browser.close();
  server.close();
}
