import test from 'node:test';
import assert from 'node:assert/strict';
import {GroupCallSeat, rosterBinding, checkedRoomInvitation} from '../apps/messenger/android/app/src/main/assets/messenger-group-call/protocol.mjs';
import {GroupCallMesh,GroupSpeaker,incomingVolume} from '../apps/messenger/android/app/src/main/assets/messenger-group-call/mesh.mjs';
import {fixture,users,bound,knownRoom} from './fixtures/group-call/fixture.mjs';

test('consent is required from three distinct verified group devices',async()=>{
  const {room,seats,events,announce}=await fixture();
  const seat=seats[0];
  await assert.rejects(GroupCallSeat.accept(announce,room,users[1],'two',{microphone:false,camera:false,stun:true}));
  await assert.rejects(GroupCallSeat.accept(announce,room,'@outside:fixture.invalid','four',{microphone:true,camera:false,stun:false}));
  for(const e of events.slice(0,2)) await seat.addVerifiedAcceptance(e,bound(e.sender,e.content),room);
  assert.equal(seat.ready,false); assert.throws(()=>new GroupCallMesh(seat,{}));
  const last=events[2];await seat.addVerifiedAcceptance(last,bound(last.sender,last.content),room);
  assert.equal(seat.ready,true);
});
test('independent directional keys, complete transcript, ordered authenticated delivery',async()=>{
  const {room,seats,agree}=await fixture(true); await agree();
  for(let a=0;a<3;a++)for(let b=0;b<3;b++)if(a!==b) {
    const c=3-a-b;
    const description={type:'offer',sdp:'synthetic fingerprint '+a+' to '+b};
    const box=await seats[a].seal(users[b],description,room);
    assert.equal(JSON.stringify(box).includes(description.sdp),false);
    await assert.rejects(seats[c].open({...box,to:users[c]},room),'the other accepted group member has no edge key');
    await assert.rejects(seats[a].open({...box,from:users[b],to:users[a]},room),'reverse direction is a different key');
    assert.deepEqual(await seats[b].open(box,room),description);
    await assert.rejects(seats[b].open(box,room));
  }
});
test('changed roster, transient membership event, incomplete lease and identity downgrade abort all subsequent use',async()=>{
  const changes=[
    s=>s.members.push({id:'@guest:fixture.invalid',membership:'invite',verified:true,membershipEvent:'$pending'}),
    s=>s.members[1].membership='invite',s=>s.members[2].verified=false,s=>s.members[1].membershipEvent='$rejoin',
    s=>s.epoch='new-epoch',s=>s.complete=false,s=>s.leaseHealthy=false,s=>s.online=false,s=>s.encrypted=false,s=>s.group=false];
  for(const change of changes) {
    const {room,seats,agree}=await fixture(); await agree();
    const next=structuredClone(room);change(next);
    assert.throws(()=>seats[1].revalidate(next));assert.equal(seats[1].signal.aborted,true);
    await assert.rejects(seats[1].seal(users[0],{},room));
  }
  const room=knownRoom();room.members[1]=room.members[0];assert.throws(()=>rosterBinding(room));
});
test('unauthenticated events, device substitution, and equivocation end enrollment',async()=>{
  for(const change of [
    (event,binding)=>{event.sender=users[2]},(event,binding)=>{event.verified=false},
    (event,binding)=>{event.encrypted=false},(event,binding)=>{binding.device='OTHER'},
    (event,binding)=>{binding.call='another-call'},(event,binding)=>{event.content.context[4]=!event.content.context[4]},
    (event,binding)=>{event.room='!other:fixture.invalid'}]) {
    const {room,seats,events}=await fixture();const e=events[1];const b=bound(e.sender,e.content);change(e,b);
    await assert.rejects(seats[0].addVerifiedAcceptance(e,b,room));
    assert.equal(seats[0].signal.aborted,true);
  }
  const {room,seats,events,announce}=await fixture();
  const e=events[1];await seats[0].addVerifiedAcceptance(e,bound(e.sender,e.content),room);
  const duplicate=await GroupCallSeat.accept(announce,room,users[1],'SECOND',{microphone:true,camera:false,stun:false});
  const newEvent={...e,content:duplicate.contribution};
  await assert.rejects(seats[0].addVerifiedAcceptance(newEvent,bound(e.sender,newEvent.content),room));
});
test('expired invitation and mismatched inviter are rejected before media consent',async()=>{
  let now=16_000_000;const {room,announce,seats}=await fixture(false,()=>now);
  assert.throws(()=>checkedRoomInvitation({...announce,sender:users[2]},room,now));
  now+=90_000;assert.throws(()=>checkedRoomInvitation(announce,room,now));
  assert.throws(()=>seats[1].contribution);assert.equal(seats[1].signal.aborted,true);
});

test('remote acceptances cannot bypass the local authenticated device binding',async()=>{
  const {room,seats,events}=await fixture();
  for(const event of events.slice(1)) await seats[0].addVerifiedAcceptance(event,bound(event.sender,event.content),room);
  assert.equal(seats[0].ready,false);
  const self=events[0];await seats[0].addVerifiedAcceptance(self,bound(self.sender,self.content),room);
  assert.equal(seats[0].ready,true);
});
test('the optional STUN choice belongs only to the consenting device',async()=>{
  const {room,announce}=await fixture(true);
  const peers=await Promise.all(users.map((user,i)=>GroupCallSeat.accept(announce,room,user,'device'+i,
    {microphone:true,camera:true,stun:i===1})));
  assert.deepEqual(peers.map(p=>p.mediaConsent.stun),[false,true,false]);
  for(const seat of peers) assert.deepEqual(Object.keys(seat.contribution).sort(),['context','seat']);
});

test('a muted video viewer joins the same verified call without granting a camera',async()=>{
  const {room,announce,seats}=await fixture(true);
  const options={microphone:true,camera:false,receiveOnly:true,muted:true,stun:false};
  const viewer=await GroupCallSeat.accept(announce,room,users[1],'PHONE1',options);
  assert.deepEqual(viewer.mediaConsent,{video:false,receiveOnly:true,muted:true,stun:false});
  assert.equal(Object.isFrozen(viewer.mediaConsent),true);
  assert.deepEqual(viewer.contribution.context,seats[0].contribution.context);
  assert.deepEqual(Object.keys(viewer.contribution).sort(),['context','seat']);
  const participants=[seats[0],viewer,seats[2]];
  for(const peer of participants) {
    for(const source of participants) {
      await peer.addVerifiedAcceptance({ ...announce,sender:source.self,content:source.contribution },
        bound(source.self,source.contribution),room);
    }
    assert.equal(peer.ready,true);
  }
  const audio=await fixture(false);
  for(const invalid of [{microphone:false},{camera:true},{receiveOnly:false},{muted:'yes'}]) {
    await assert.rejects(GroupCallSeat.accept(announce,room,users[1],'PHONE1',{...options,...invalid}));
  }
  await assert.rejects(GroupCallSeat.accept(audio.announce,audio.room,users[1],'PHONE1',options));
  await assert.rejects(GroupCallSeat.accept(audio.announce,audio.room,users[1],'PHONE1',
    {...options,receiveOnly:false,camera:true}));
  for(const seat of [...seats,...audio.seats,viewer]) seat.close();
});

test('speaker indication uses only fresh incoming audio levels and clears on silence',()=>{
  const track={kind:'audio',readyState:'live',muted:false};
  const receiver={track,getSynchronizationSources:()=>[
    {timestamp:0,audioLevel:1},{timestamp:999,audioLevel:0.2},{timestamp:999,audioLevel:5},
    {timestamp:999,audioLevel:NaN},{timestamp:1200,audioLevel:1},
  ]};
  const pc={iceConnectionState:'connected',getReceivers:()=>[receiver]};
  assert.equal(incomingVolume(pc,1000),0.2);
  assert.equal(incomingVolume(pc,3000),0);
  assert.equal(incomingVolume({...pc,iceConnectionState:'disconnected'},1000),0);
  receiver.getSynchronizationSources=()=>[{timestamp:performance.timeOrigin+960,audioLevel:0.14}];
  assert.equal(incomingVolume(pc,1000),0.14);
  assert.equal(incomingVolume(pc,2000),0);
  track.muted=true;
  assert.equal(incomingVolume(pc,1000),0);
  track.muted=false;
  receiver.getSynchronizationSources=undefined;
  assert.equal(incomingVolume(pc,1000),0);
  const speaker=new GroupSpeaker();
  assert.equal(speaker.update([0.005,0],0),-1);
  assert.equal(speaker.update([0.1,0],250),0);
  assert.equal(speaker.update([0.1,0.11],500),0);
  assert.equal(speaker.update([0.1,0.4],750),1);
  assert.equal(speaker.update([0,0],1000),1);
  assert.equal(speaker.update([0,0],1750),-1);
  assert.equal(new GroupSpeaker().update([0,0],1000),-1);
});

test('unexpected camera capture ends an audio-only session before preview or negotiation',async t=>{
  const {room,seats,agree}=await fixture(false);
  await agree();
  const tracks=['audio','video'].map(kind=>({kind,enabled:true,stop(){this.stopped=true;}}));
  const browser={
    document:{visibilityState:'visible',addEventListener(){}},
    window:{addEventListener(){}},
    navigator:{mediaDevices:{async getUserMedia(options){
      assert.equal(options.video,false);
      return {getTracks:()=>tracks,getVideoTracks:()=>[tracks[1]],getAudioTracks:()=>[tracks[0]]};
    }}},
  };
  for(const [key,value] of Object.entries(browser)) {
    const prior=Object.getOwnPropertyDescriptor(globalThis,key);
    Object.defineProperty(globalThis,key,{value,configurable:true});
    t.after(()=>{if(prior)Object.defineProperty(globalThis,key,prior);else delete globalThis[key];});
  }
  t.after(()=>seats.forEach(s=>s.close()));
  const mesh=new GroupCallMesh(seats[0],{
    frameProtection:async()=>({close(){},attach(){assert.fail("Attached a video track");}}),
    authority:{subscribe:()=>()=>{},read:async()=>room},
    onClose:()=>{},onLocal:()=>assert.fail('Preview opened'),send:()=>assert.fail('Signalling started'),
  });
  await assert.rejects(mesh.start(),/Unexpected camera track/);
  assert.equal(seats[0].signal.aborted,true);
  assert.ok(tracks.every(track=>track.stopped));
});

test('a missing or interrupted voice effect cannot publish the original mic to either group peer',async t=>{
  let processing;
  let original;
  const browser={
    document:{visibilityState:'visible',addEventListener(){}},
    window:{addEventListener(){},VellivexVoiceChain:(...args)=>processing(...args)},
    navigator:{mediaDevices:{async getUserMedia(){
      const tracks=[original];
      return {getTracks:()=>tracks,getVideoTracks:()=>[],getAudioTracks:()=>tracks,
        removeTrack(track){assert.equal(track,original);tracks.pop();},
        addTrack(track){tracks.push(track);}};
    }}},
  };
  for (const [key,value] of Object.entries(browser)) {
    const prior=Object.getOwnPropertyDescriptor(globalThis,key);
    Object.defineProperty(globalThis,key,{value,configurable:true});
    t.after(()=>{if(prior)Object.defineProperty(globalThis,key,prior);else delete globalThis[key];});
  }
  for(const reason of ['missing','original','cancelled']) {
    const {room,seats,agree}=await fixture(false);
    await agree();
    const track=()=>({kind:'audio',readyState:'live',enabled:true,stop(){this.readyState='ended';}});
    original=track();
    const processed=track();
    let failed=0,started=0;
    processing=async(input,effect)=>{
      assert.equal(input.enabled,false);
      assert.equal(effect,'Higher');
      if(reason==='missing')throw Error('Voice unavailable');
      if(reason==='cancelled')seats[0].close();
      return {track:reason==='original'?input:processed,mute(){},close(){processed.stop();}};
    };
    const mesh=new GroupCallMesh(seats[0],{
      frameProtection:async()=>({close(){},attach(){started++;}}),voiceEffect:'Higher',onVoiceFailure(){failed++;},
      authority:{subscribe:()=>()=>{},read:async()=>room},onClose(){},onLocal(){started++;},send(){started++;},
    });
    await assert.rejects(mesh.start());
    assert.equal(started,0);
    assert.equal(seats[0].signal.aborted,true);
    assert.equal(original.readyState,'ended');
    if(reason!=='missing')assert.equal(processed.readyState,'ended');
    assert.equal(failed,reason==='cancelled'?0:1);
    for(const seat of seats)seat.close();
  }
});

test('group video publishes only the masked track and stops on a mask failure',async t=>{
  let camera,mic,maskCamera;
  const browser={
    document:{visibilityState:'visible',addEventListener(){}},
    window:{addEventListener(){},VellivexCameraMask:(...args)=>maskCamera(...args)},
    navigator:{mediaDevices:{async getUserMedia(){
      const video=[camera];
      return {getTracks:()=>[mic,...video],getVideoTracks:()=>video,getAudioTracks:()=>[mic],
        removeTrack(track){assert.equal(track,camera);video.pop();},
        addTrack(track){video.push(track);}};
    }}},
  };
  for(const [key,value] of Object.entries(browser)) {
    const prior=Object.getOwnPropertyDescriptor(globalThis,key);
    Object.defineProperty(globalThis,key,{value,configurable:true});
    t.after(()=>{if(prior)Object.defineProperty(globalThis,key,prior);else delete globalThis[key];});
  }
  for(const reason of ['missing','raw','cancelled','runtime']) {
    const {room,seats,agree}=await fixture(true);
    await agree();
    const track=kind=>({kind,readyState:'live',enabled:true,stop(){this.readyState='ended';}});
    camera=track('video');mic=track('audio');
    const masked=track('video');
    let failed=0,preview=0,negotiating=0,edited=0,fail;
    maskCamera=(source,rear,callback)=>{
      assert.equal(source,camera);
      assert.equal(rear,false);
      if(reason==='missing')throw Error('Mask unavailable');
      if(reason==='cancelled')seats[0].close();
      fail=callback;
      return {track:reason==='raw'?camera:masked,edit(){edited++;},close(){masked.stop();source.stop();}};
    };
    const mesh=new GroupCallMesh(seats[0],{
      frameProtection:async()=>({close(){},attach(){negotiating++;}}),maskOnStart:true,onMaskFailure(){failed++;},
      authority:{subscribe:()=>()=>{},read:async()=>room},onClose(){},send(){negotiating++;},
      onLocal(stream){
        preview++;
        assert.deepEqual(stream.getVideoTracks(),[masked]);
        assert.equal(stream.getTracks().includes(camera),false);
        mesh.setCamera(false);
        assert.equal(camera.enabled,false);
        assert.equal(masked.enabled,false);
        mesh.setCamera(true);
        mesh.editMask();
        fail();
      },
    });
    await assert.rejects(mesh.start());
    assert.equal(negotiating,0);
    assert.equal(edited,reason==='runtime'?1:0);
    assert.equal(preview,reason==='runtime'?1:0);
    assert.equal(seats[0].signal.aborted,true);
    assert.equal(camera.readyState,'ended');
    assert.equal(mic.readyState,'ended');
    if(reason!=='missing')assert.equal(masked.readyState,'ended');
    assert.equal(failed,reason==='cancelled'?0:1);
    for(const seat of seats)seat.close();
  }
});
