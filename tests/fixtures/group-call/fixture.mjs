// Synthetic equivalents of an authenticated homeserver seat and a strictly verified encrypted Matrix event.
import {groupInvitation,GroupCallSeat} from '../../../apps/messenger/android/app/src/main/assets/messenger-group-call/protocol.mjs';
export const users=['@a:fixture.invalid','@b:fixture.invalid','@c:fixture.invalid'];
export function knownRoom() {
  return {room:'!group:fixture.invalid',epoch:'fixture-epoch',encrypted:true,group:true,complete:true,online:true,
    leaseHealthy:true,members:users.map((id,i)=>({id,membershipEvent:'$member'+i,membership:'join',verified:true}))};
}
export function envelope(user,room,content){return {sender:user,room:room.room,verified:true,encrypted:true,content};}
export function bound(user,content){return {user,device:content.seat[1],publicKey:content.seat[2],call:content.context[1]};}
export async function fixture(video=false,clock=Date.now) {
  const room=knownRoom(), invite=groupInvitation(room,users[0],video,clock());
  const announce=envelope(users[0],room,invite);
  const seats=await Promise.all(users.map((u,i)=>GroupCallSeat.accept(announce,room,u,'PHONE'+i,
    {microphone:true,camera:video,stun:false},clock)));
  const events=seats.map(s=>envelope(s.self,room,s.contribution));
  async function agree() {
    for(const seat of seats) for(const e of events) await seat.addVerifiedAcceptance(e,bound(e.sender,e.content),room);
  }
  return {room,invite,announce,seats,events,agree};
}
