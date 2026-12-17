import {GroupCallSeat} from './protocol.mjs';
import {GroupCallMesh} from './mesh.mjs';
const host=window.MessengerGroupCall;
let seat, mesh, snapshot, updated=0, queue=Promise.resolve(), stopped=false, video=false;
let mediaRelay, relayOnly = false;
const streams=new Map();
function stop(){
  if(stopped)return;
  stopped=true;
  mediaRelay=undefined;
  mesh?.stop();
  seat?.close();
  for(const node of document.querySelectorAll('video'))node.srcObject=null;
}
function failed(){if(!stopped){stop();host.failed();}}
function refresh(room){snapshot=room;updated=performance.now();seat?.revalidate(room);}
function streamFor(user,stream){
  if(stopped||streams.get(user)===stream)return;
  const figure=document.createElement('figure');
  const player=document.createElement('video');
  player.autoplay=true;player.playsInline=true;player.muted=false;
  const name=document.createElement('figcaption');name.textContent=user;
  figure.append(player,name);document.querySelector('main').append(figure);
  streams.set(user,stream);player.srcObject=stream;
  player.play().catch(failed);
}
async function handle(cmd){
  if(stopped)return;
  switch(cmd.op){
    case 'accept': {
      if(seat)throw Error();
      video=cmd.consent.camera;
      relayOnly=cmd.relayOnly===true;
      mediaRelay=cmd.consent.stun===true || relayOnly ? cmd.mediaRelay : undefined;
      if (relayOnly && !mediaRelay) throw Error();
      refresh(cmd.room);
      seat=await GroupCallSeat.accept(cmd.invite,cmd.room,cmd.self,cmd.device,cmd.consent);
      if(stopped){seat.close();return;}
      host.contribution(JSON.stringify(seat.contribution));
      break;
    }
    case 'event': {
      await seat.addVerifiedAcceptance(cmd.event,cmd.device,cmd.room);
      if(seat.ready&&!stopped)host.verified();
      break;
    }
    case 'start': {
      if(!seat.ready||mesh)throw Error();
      mesh=new GroupCallMesh(seat,{mediaRelay,relayOnly,
        onActivity:(index,token)=>host.callActivity(index,token),authority:{
        read:async()=>{if(stopped || performance.now()-updated>4200)throw Error();return snapshot;},
        subscribe:()=>()=>{},
      },send:box=>host.send(JSON.stringify(box)),onRemote:streamFor,
        onLocal:stream=>{if(video)document.getElementById('self').srcObject=stream;},
        onState:value=>host.status(value),onClose:()=>{if(!stopped){stop();host.failed();}}});
      await mesh.start();if(!stopped)host.linksReady();
      break;
    }
    case 'receive': await mesh.receive(cmd.box);break;
    default: throw Error();
  }
}
window.groupCommand = raw=>{
  try {
    const cmd=JSON.parse(raw);
    if(cmd.op==='stop'){stop();return;}
    if(stopped)return;
    if(cmd.op==='lease'){refresh(cmd.room);return;}
    if(cmd.op==='mute'){mesh?.setMuted(cmd.value===true);return;}
    if(cmd.op==='gesture'){window.VellivexCallControls?.share(cmd.value);return;}
    if(cmd.op==='switchCamera'){
      mesh?.switchCamera().then(rear=>{
        if (!stopped) document.getElementById('self').style.transform=rear?'none':'scaleX(-1)';
      }).catch(()=>{if(!stopped)host.callActivity(0,'camerr');});
      return;
    }
    if(cmd.op==='camera'){mesh?.setCamera(cmd.value===true);return;}
    queue=queue.then(()=>handle(cmd)).catch(failed);
  } catch {failed();}
};
window.addEventListener('pagehide',stop);
host.ready();
