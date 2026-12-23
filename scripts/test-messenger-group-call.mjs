// Three independent browser processes exchange real WebRTC media on the loopback runner.
// Authentication inputs are synthetic; this script has no credentials and exposes no public service.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {randomBytes} from 'node:crypto';
import {chromium} from 'playwright';
import {library,media} from './messenger-call-worker.mjs';
import {groupInvitation} from '../apps/messenger/android/app/src/main/assets/messenger-group-call/protocol.mjs';
import {knownRoom,users,envelope} from '../tests/fixtures/group-call/fixture.mjs';

const base=new URL('../apps/messenger/android/app/src/main/assets/messenger-group-call/',import.meta.url);
const resources=new Map(await Promise.all(['protocol.mjs','mesh.mjs'].map(async file=>['/'+file,await readFile(new URL(file,base))])));
resources.set('/controls.js',await readFile(new URL('../messenger-call/controls.js',base)));
resources.set('/media.js',media);
resources.set('/media-library.js',library);
const server=createServer((req,res)=>{
  if(req.url==='/'){res.setHeader('Content-Type','text/html');res.end('<!doctype html><title>Local group-call fixture</title>');}
  else if(resources.has(req.url)){res.setHeader('Content-Type','text/javascript');res.end(resources.get(req.url));}
  else {res.writeHead(404);res.end();}
});
await new Promise((resolve,reject)=>server.once('error',reject).listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
const authority=spawn('python',['-B',fileURLToPath(new URL('../tests/fixtures/group-call/authority_rpc.py',import.meta.url))],
  {stdio:['pipe','pipe','inherit']});
const requests=new Map(); let request=0;
const replies=createInterface({input:authority.stdout});
replies.on('line',line=>{
  const reply=JSON.parse(line), q=requests.get(reply.request);
  if (!q) return;
  requests.delete(reply.request);
  if(reply.denied)q.reject(Error('Roster lease or signaling access denied'));else q.resolve(reply.value);
});
function authorityFailed(){
  for(const q of requests.values())q.reject(Error('Fixture authority stopped'));
  requests.clear();
}
authority.on('error',authorityFailed);authority.on('exit',authorityFailed);
function rpc(op,id,slot,fields={}) {
  return new Promise((resolve,reject)=>{
    const n=++request;requests.set(n,{resolve,reject});
    authority.stdin.write(JSON.stringify({op,id,slot,request:n,...fields})+'\n',error=>{
      if(error){requests.delete(n);reject(error);}
    });
  });
}
const browsers=[];
const relayFixture=process.env.MESSENGER_LOCAL_TURN_FIXTURE
  ? JSON.parse(await readFile(process.env.MESSENGER_LOCAL_TURN_FIXTURE,'utf8')) : null;
try {
  for(let i=0;i<3;i++)browsers.push(await chromium.launch({executablePath:process.env.CHROME_EXECUTABLE||undefined,
    args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--autoplay-policy=no-user-gesture-required']}));
  for(const [video,viewer] of [[false,-1],[true,-1],[true,1]]){
    const room=knownRoom(), fixture=[];
    const id=randomBytes(16).toString('base64url');
    const [boundRoom,epoch,members]=await rpc('create',id,0);
    assert.equal(boundRoom,room.room); assert.deepEqual(members,room.members.map(m=>[m.id,m.membershipEvent]));
    room.epoch=epoch;
    const invite={...groupInvitation(room,users[0],video),id};
    const announcement=envelope(users[0],room,invite);
    const frameKeys=Object.fromEntries(users.map(user=>[user,randomBytes(32).toString('base64url')]));
    const cursors=users.map(()=>new Map(users.map(user=>[user,0])));
    try {
      const events=[];
      for(const [i,browser] of browsers.entries()){
        // The middle seat is both an offerer and an answerer, exercising both video directions.
        const receiveOnly=i===viewer;
        const ctx=await browser.newContext({permissions:receiveOnly?['microphone']:['microphone','camera']});
        const page=await ctx.newPage();fixture.push({ctx,page});
        await page.route('**/*',route=>new URL(route.request().url()).origin===origin ? route.continue():route.abort());
        await page.exposeFunction('fixtureLease',()=>rpc('lease',id,i));
        await page.exposeFunction('fixtureSend',async box=>{
          assert.equal(box.from,users[i]);assert.ok(users.includes(box.to));assert.equal(box.id,invite.id);
          assert.equal('sdp' in box,false);assert.ok(box.data.length<94_000);await rpc('send',id,i,{box});
        });
        await page.goto(origin);
        await page.addScriptTag({url:origin+'/media-library.js'});
        await page.addScriptTag({url:origin+'/media.js'});
        await page.addScriptTag({url:origin+'/controls.js'});
        const content=await page.evaluate(async ({announcement,room,user,device,video,relay,receiveOnly})=>{
          const {GroupCallSeat}=await import('/protocol.mjs');
          const {GroupCallMesh}=await import('/mesh.mjs');
          const connections=[],tracks=[],watchers=new Set();
          const Native=window.RTCPeerConnection;
          window.RTCPeerConnection=class extends Native {
            constructor(opts){
              if(opts.encodedInsertableStreams!==true)throw Error('Missing encoded frame protection');
              if(relay){
                if(opts.iceServers.length!==1 || opts.iceTransportPolicy!=='relay' || JSON.stringify(opts.iceServers[0])!==JSON.stringify(relay))
                  throw Error('Missing local relay configuration');
              }else if(opts.iceServers.length)throw Error('Unexpected external ICE');
              super(opts);connections.push(this);
            }
            addTrack(track,...args){
              if(receiveOnly && (track.kind!=='audio'||track.enabled))throw Error('Seat published before unmute');
              return super.addTrack(track,...args);
            }
          };
          const get=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
          navigator.mediaDevices.getUserMedia=async options=>{
            if(receiveOnly && options.video!==false)throw Error('Unexpected camera request');
            window.fixture.captureCount++;
            const stream=await get(options);tracks.push(...stream.getTracks());return stream;
          };
          const seat=await GroupCallSeat.accept(announcement,room,user,device,
            {microphone:true,camera:video&&!receiveOnly,stun:Boolean(relay),receiveOnly,muted:receiveOnly});
          window.fixture={seat,connections,tracks,watchers,room,captureCount:0,remote:new Map(),ended:false,activities:[],
            init(keys){
              const f=window.fixture;
              f.mesh=new GroupCallMesh(seat,{mediaRelay:relay,relayOnly:Boolean(relay),
                frameProtection:peer=>window.VellivexMedia([keys[user],keys[peer]],
                  JSON.stringify(['Vellivex trio media 2',seat.contribution.context[1],[user,peer].sort()]),()=>f.mesh.stop()),
                onActivity:(index,value)=>f.activities.push([index,value]),authority:{read:async()=>{
                  const lease=await window.fixtureLease();
                  if(lease.binding[1]!==f.room.epoch||lease.devices.length!==3)throw Error('Incomplete group authority');
                  return f.room;
                },subscribe:cb=>{watchers.add(cb);return()=>watchers.delete(cb);}},
                send:window.fixtureSend,onClose:()=>{f.ended=true;},onRemote:(id,stream)=>{
                  if(f.remote.has(id))return;f.remote.set(id,stream);
                  const v=document.createElement('video');v.autoplay=true;v.playsInline=true;v.srcObject=stream;document.body.append(v);
                }});
            }};
          return seat.contribution;
        },{announcement,room,user:users[i],device:'PHONE'+i,video,relay:relayFixture?.[i],receiveOnly});
        await rpc('accept',id,i,{publicKey:content.seat[2]});
        events.push(envelope(users[i],room,content));
      }
      // Until ALL three users have accepted, nobody has called getUserMedia or created a connection.
      for(const {page} of fixture)assert.deepEqual(await page.evaluate(()=>[fixture.captureCount,fixture.connections.length]),[0,0]);
      for(const {page} of fixture)for(const event of events){
        const {devices}=await rpc('lease',id,fixture.findIndex(item=>item.page===page));
        const actual=devices.find(([u])=>u===event.sender);
        assert.ok(actual);
        const device={user:actual[0],device:actual[1],publicKey:actual[2],call:id};
        await page.evaluate(({event,device})=>fixture.seat.addVerifiedAcceptance(event,device,fixture.room),{event,device});
      }
      await Promise.all(fixture.map(({page})=>page.evaluate(async keys=>{fixture.init(keys);await fixture.mesh.start();},frameKeys)));
      const deliverUntil=Date.now()+45_000;let connected=false, endpoints=[];
      while(Date.now()<deliverUntil){
        for(const [i,{page}] of fixture.entries()){
          for(const sender of users.filter(u=>u!==users[i])){
            const updates=await rpc('poll',id,i,{sender,after:cursors[i].get(sender)});
            for(const [seq,box] of updates){
              await page.evaluate(box=>fixture.mesh.receive(box),box);
              cursors[i].set(sender,seq);
            }
          }
        }
        endpoints=await Promise.all(fixture.map(({page})=>page.evaluate(async()=>{
          const links=[];
          for(const pc of fixture.connections){
            const stats=await pc.getStats();
            const inbound=[...stats.values()].filter(r=>r.type==='inbound-rtp'&&r.bytesReceived>0&&r.packetsReceived>0);
            const transport=[...stats.values()].find(r=>r.type==='transport'&&r.selectedCandidatePairId);
            const pair=stats.get(transport?.selectedCandidatePairId);
            links.push({ice:pc.iceConnectionState,
              relayed:stats.get(pair?.localCandidateId)?.candidateType==='relay' && stats.get(pair?.remoteCandidateId)?.candidateType==='relay',
              audio:inbound.some(r=>r.kind==='audio'&&r.totalSamplesReceived>0),
              video:inbound.some(r=>r.kind==='video'&&r.framesDecoded>0)});
          }
          return {ended:fixture.ended,captures:fixture.captureCount,streams:fixture.remote.size,links};
        })));
        if(endpoints.some(p=>p.ended))break;
        connected=endpoints.every((p,i)=>p.captures===1&&p.streams===2&&p.links.length===2&&
          p.links.every((link,j)=>link.audio&&link.video===(video&&users.filter(u=>u!==users[i])[j]!==users[viewer])&&
            (!relayFixture||link.relayed)));
        if(connected)break;
        await new Promise(resolve=>setTimeout(resolve,100));
      }
      assert.equal(connected,true,'Expected received RTP and decoded media at all six links: '+JSON.stringify(endpoints));
      if(viewer>=0)assert.equal(await fixture[viewer].page.evaluate(async()=>{
        const f=fixture;
        if(f.tracks.length!==1||f.tracks[0].kind!=='audio'||f.tracks[0].enabled)return false;
        f.mesh.setCamera(true);
        await f.mesh.switchCamera();
        f.mesh.setMuted(false);
        return f.tracks[0].enabled && f.captureCount===1 && f.connections.every(pc=>
          pc.getSenders().every(sender=>!sender.track||sender.track.kind==='audio'));
      }),true);
      await Promise.all(fixture.map(({page})=>page.waitForFunction(()=>
        fixture.activities.filter(([,token])=>token==='ready').length===2,undefined,{timeout:8000})));
      await fixture[0].page.evaluate(()=>window.VellivexCallControls.share('heart'));
      for (const {page} of fixture.slice(1)) {
        await page.waitForFunction(()=>fixture.activities.some(([seat,token])=>seat===0&&token==='heart'),undefined,{timeout:6000});
      }
      for(const {page} of fixture) {
        assert.equal(await page.evaluate(video=>{
          fixture.mesh.setMuted(true);if(video)fixture.mesh.setCamera(false);
          return fixture.tracks.every(track=>!track.enabled);
        },video),true);
      }
      // The authority receives a fourth invitation, even though the returned list of joined users is unchanged.
      await rpc('membershipEvent',id,0);
      await Promise.all(fixture.map(({page})=>page.waitForFunction(()=>fixture.ended&&
        fixture.tracks.every(t=>t.readyState==='ended')&&fixture.connections.every(pc=>pc.signalingState==='closed'),
        undefined,{timeout:8000})));
      console.log('PASS: three independent '+(video?'audio/video':'audio')+' endpoints'+
        (viewer>=0?' including one muted camera-free viewer':'')+
        ', six received RTP links and roster-triggered capture release.');
    } finally {await Promise.all(fixture.map(({ctx})=>ctx.close()));}
  }
} finally {
  await Promise.all(browsers.map(b=>b.close()));
  authority.stdin.end();replies.close();authority.kill();
  await new Promise(resolve=>server.close(resolve));
}
