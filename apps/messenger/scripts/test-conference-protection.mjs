// SPDX-License-Identifier: GPL-3.0-or-later
// The same packaged capture hooks used by the conference WebView. Route all
// requests locally. This exercises browser media, not a live conference.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createServer} from 'node:http';
import {execFileSync} from 'node:child_process';

export async function checkConferenceProtection(browser, assets) {
  const root = new URL('messenger-call/',assets);
  const script = name=>readFile(new URL(name+'.js',root),'utf8');
  const scripts = (await Promise.all(['conference-data','voice-chain','camera-mask','conference-protection'].map(script))).join('\n');
  const source = await script('voice-worklet-source');
  const processor = source.slice(source.indexOf('String.raw') + 11,source.lastIndexOf(String.fromCharCode(96)+';'));
  assert.match(processor,/registerProcessor\('vellivex-pitch'/);

  for (const [voice,mask,problem] of [
    ['Bright',true,'widget handshake'], ['Lower',false], ['Higher',true], ['Deep',true], ['Bright',false], ['Original',true],
    ['Deep',true,'missing module'], ['Bright',true,'unapproved track'], ['Lower',false,'raw replacement'],
    ['Deep',true,'missing hook']
  ]) {
    // Chromium can fetch worklets outside Playwright's page routing.
    // Bind only to loopback to exercise a real same-origin module request.
    const server = createServer((request,response)=>{
      if (request.url === '/element-call/vellivex-voice-processor.js' && problem!=='missing module') {
        response.writeHead(200,{'Content-Type':'text/javascript'});
        response.end(processor);
      } else {
        response.writeHead(404);
        response.end();
      }
    });
    await new Promise((resolve,reject)=>server.once('error',reject).listen(0,'127.0.0.1',resolve));
    const origin = 'http://127.0.0.1:'+server.address().port;
    const page = await browser.newPage({permissions:['camera','microphone']});
    page.setDefaultTimeout(10000);
    try {
      const errors = [];
      page.on('pageerror',e=>errors.push(e.message));
      await page.route('**/*',async route=>{
        const url = new URL(route.request().url());
        if (url.origin!==origin) return route.abort();
        if (url.pathname==='/element-call/vellivex-voice-processor.js' && problem!=='missing module') {
          return route.fulfill({contentType:'text/javascript',body:processor});
        }
        if (problem==='widget handshake' && /^\/element-call\/[a-zA-Z0-9._/-]+$/.test(url.pathname)) {
          const contentType = {js:'text/javascript',mjs:'text/javascript',wasm:'application/wasm',
            html:'text/html', css:'text/css',json:'application/json'}[url.pathname.split('.').at(-1)] || 'application/octet-stream';
          let body;
          try {
            body = url.pathname==='/element-call/config.json' ? '{"matrix_rtc_mode":"compatibility"}' :
              execFileSync('unzip',['-p',process.env.MESSENGER_ELEMENT_BUNDLE,'assets'+url.pathname],
                {maxBuffer:5*1024*1024,stdio:['ignore','pipe','ignore']});
          } catch { return route.abort(); }
          return route.fulfill({contentType,body,headers:{'Content-Security-Policy':"default-src 'none'; script-src 'self' 'wasm-unsafe-eval' "+
            "'sha256-pQY0fuQAnnVQH5nQfjo80rzGkQzeN3JeAtAJ+1KcD4k=' 'sha256-3042zLa3JXvrJe/2n8P/XpIKwqBdNTu7fwbLZUNrzZQ='; "+
            "style-src 'self' 'unsafe-inline'; font-src 'self' data:; img-src 'self' data: blob:; media-src 'self' blob:; "+
            "worker-src 'self' blob:; frame-src 'none'; object-src 'none'; base-uri 'none'; connect-src 'self'"}});
        }
        if (url.pathname!=='/element-call/index.html') return route.abort();
        return route.fulfill({contentType:'text/html',headers:{
          'Content-Security-Policy':"default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; media-src 'self' blob:; worker-src 'self' blob:; frame-src 'none'"
        },body:'<!doctype html><title>Local conference fixture</title>'});
      });
      const setup = ({problem})=>{
        const media = navigator.mediaDevices;
        if (!media) return;
        const get = media.getUserMedia.bind(media);
        window.originals = [];
        window.events = [];
        window.addEventListener('message',event=>{
          if (event.origin===location.origin && event.source===window && event.data?.api==='fromWidget' &&
              event.data.widgetId==='vx-test' && event.data.action==='supported_api_versions') window.widgetReady = true;
        });
        window.VellivexCallHost = {postMessage:event=>window.events.push(event)};
        window.unprocessed = media.getUserMedia = async options=>{
          const stream = await get(options);
          window.originals.push(...stream.getTracks());
          return stream;
        };
        if (problem==='missing hook') Object.defineProperty(media,'getUserMedia',{writable:false,configurable:false});
      };
      await page.addInitScript({content:'('+setup.toString()+')('+JSON.stringify({problem})+');\n'+scripts+'\nwindow.VellivexConferenceProtection('+JSON.stringify(voice)+','+mask+');'});
      const widget = problem==='widget handshake' ? '#?'+new URLSearchParams({
        widgetId:'vx-test',parentUrl:origin,userId:'@tester:fixture.test',deviceId:'TEST',
        roomId:'!private:fixture.test',baseUrl:'https://messenger.example.test',intent:'start_call_voice',
        confineToRoom:'true',allowIceFallback:'false',perParticipantE2EE:'true'
      }) : '';
      await page.goto(origin+'/element-call/index.html'+widget,{waitUntil:'commit'});
      await page.waitForFunction(()=>window.events?.length>0);
      const ready = 'conference-effects-ready', failed = 'conference-effects-unavailable';
      if (problem==='missing hook') {
        assert.deepEqual(await page.evaluate(()=>window.events),[failed]);
        continue;
      }
      assert.deepEqual(await page.evaluate(()=>window.events),[ready]);
      if (widget) {
        try { await page.waitForFunction(()=>window.widgetReady); }
        catch (e) { assert.deepEqual(errors,[]); throw e; }
      }
      const report = await page.evaluate(async ({voice,mask,problem})=>{
        const capture = options=>navigator.mediaDevices.getUserMedia(options);
        const allEnded = tracks=>tracks.every(t=>t.readyState==='ended');
        const peer = new RTCPeerConnection();
        const result = {};
        try {
          const stream = await capture({audio:true,video:mask});
          const audio = stream.getAudioTracks()[0];
          const video = stream.getVideoTracks()[0];
          result.changed = (voice==='Original' || !window.originals.includes(audio)) &&
            (!mask || (!!video && !window.originals.includes(video)));
          const copy = stream.clone();
          const sender = peer.addTrack(copy.getAudioTracks()[0],copy);
          if (video) peer.addTransceiver(copy.getVideoTracks()[0]);
          for (const t of stream.getTracks()) t.stop();
          result.cloned = copy.getTracks().every(t=>t.readyState==='live');
          for (const t of copy.getTracks()) {
            t.enabled = false;
            if (t.enabled) throw Error();
            t.enabled = true;
          }
          if (problem==='unapproved track' || problem==='raw replacement') {
            const raw = await window.unprocessed({audio:true,video:false});
            try {
              if (problem==='raw replacement') await sender.replaceTrack(raw.getAudioTracks()[0]);
              else peer.addTransceiver(raw.getAudioTracks()[0]);
            } finally { raw.getTracks().forEach(t=>t.stop()); }
            return {unexpected:true};
          }
          const again = await capture({audio:true,video:mask});
          await sender.replaceTrack(again.getAudioTracks()[0]);
          result.replaced = voice==='Original' || !window.originals.includes(sender.track);
          await sender.replaceTrack(null);
          for (const t of copy.getTracks()) t.stop();
          for (const t of again.getTracks()) t.stop();
          result.released = allEnded(window.originals);
          const finalStream = await capture({audio:true,video:mask});
          window.dispatchEvent(new Event('pagehide'));
          result.hidden = allEnded(finalStream.getTracks().filter(t=>t.kind==='video'?mask:voice!=='Original'));
          finalStream.getTracks().forEach(t=>t.stop());
          return result;
        } catch(e) {
          return {blocked:true,released:allEnded(window.originals),name:e.name, message:e.message};
        } finally { peer.close(); }
      },{voice,mask,problem});
      if (problem && !widget) {
        assert.equal(report.blocked,true,problem);
        assert.equal(report.released,true,problem);
        assert.deepEqual(await page.evaluate(()=>window.events),[ready,failed]);
      } else {
        assert.deepEqual(report,{changed:true,cloned:true,replaced:true,released:true,hidden:true},voice);
        assert.deepEqual(await page.evaluate(()=>window.events),[ready]);
      }
      assert.deepEqual(errors,[]);
    } finally { await page.close(); server.close(); }
  }
  console.log('Passed conference capture hooks for all voices and full blur, clones, replacement, mute, stop, page exit and blocked fallback.');
}
