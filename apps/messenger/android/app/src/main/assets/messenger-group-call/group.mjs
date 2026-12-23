import {GroupCallSeat} from './protocol.mjs';
import {GroupCallMesh} from './mesh.mjs';
const host=window.MessengerGroupCall;
const preview=document.getElementById('self');
window.VellivexSelfView?.(preview, document.querySelector('main'), () => host.toggleVideoControls?.());
function syncPreview(){
  preview.hidden=stopped || !video || !preview.srcObject?.getVideoTracks().some(t=>t.enabled && t.readyState==='live');
}
let seat, mesh, snapshot, updated=0, queue=Promise.resolve(), stopped=false, video=false;
let mediaRelay, relayOnly = false;
const streams=new Map();
let focus=-1;
function focusSeat(index){
  if(![0,1,-1].includes(index))return;
  focus=index;
  for(const tile of streams.values()) tile.figure.classList.toggle('focus',tile.index===focus);
}
function stop(){
  if(stopped)return;
  stopped=true;
  mediaRelay=undefined;
  mesh?.stop();
  seat?.close();
  for(const node of document.querySelectorAll('video'))node.srcObject=null;
  syncPreview();
  streams.clear();
}
function failed(){if(!stopped){stop();host.failed();}}
function refresh(room){snapshot=room;updated=performance.now();seat?.revalidate(room);}
function streamFor(user,stream){
  if(stopped)return;
  const index=seat.peers.indexOf(user);
  if(index<0)return;
  let tile=streams.get(user);
  if(!tile){
    const figure=document.createElement('figure'), player=document.createElement('video');
    player.autoplay=true;player.playsInline=true;player.muted=false;
    const name=document.createElement('figcaption');name.textContent=user;
    figure.append(player,name);document.querySelector('main').append(figure);
    figure.style.order=String(index);
    figure.dataset.seat=String(index);
    tile={figure,player,index};streams.set(user,tile);
    focusSeat(focus);
  }
  tile.figure.classList.toggle('audio',stream.getVideoTracks().length===0);
  if(tile.player.srcObject!==stream){
    tile.player.srcObject=stream;
    tile.player.play().catch(failed);
  }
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
      mesh=new GroupCallMesh(seat,{mediaRelay,relayOnly,reduceVideo:cmd.reduceVideo===true,onSpeaker:index=>host.activeSpeaker(index),
        onActivity:(index,token)=>host.callActivity(index,token),authority:{
        read:async()=>{if(stopped || performance.now()-updated>4200)throw Error();return snapshot;},
        subscribe:()=>()=>{},
      },send:box=>host.send(JSON.stringify(box)),onRemote:streamFor,
        onLocal:stream=>{if(video){preview.srcObject=stream;syncPreview();}},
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
    if(cmd.op==='focus'){focusSeat(cmd.value);return;}
    if(cmd.op==='gesture'){window.VellivexCallControls?.share(cmd.value);return;}
    if(cmd.op==='switchCamera'){
      mesh?.switchCamera().then(rear=>{
        if (!stopped) preview.style.transform=rear?'none':'scaleX(-1)';
      }).catch(()=>{if(!stopped)host.callActivity(0,'camerr');});
      return;
    }
    if(cmd.op==='camera'){mesh?.setCamera(cmd.value===true);syncPreview();return;}
    queue=queue.then(()=>handle(cmd)).catch(failed);
  } catch {failed();}
};
window.addEventListener('pagehide',stop);
host.ready();
