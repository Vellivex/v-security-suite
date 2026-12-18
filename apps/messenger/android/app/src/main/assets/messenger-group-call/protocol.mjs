// Three-person call protocol shared by the Android client and the independent browser checks.
const VERSION = 'com.vellivex.group-call.v1';
const text = new TextEncoder();
const utf8 = new TextDecoder('utf-8', {fatal:true});
const MAX_SIGNAL = 70_000;
const INVITE_MS = 90_000;
const MAX_CALL_MS = 3_600_000;

function requireValue(value, reason = 'Invalid group call') {
  if (!value) throw new Error(reason);
}
function wire(value) { return text.encode(JSON.stringify(value)); }
function same(left, right) { return JSON.stringify(left) === JSON.stringify(right); }
function b64(bytes) {
  let raw = '';
  for (let i = 0; i < bytes.length; i += 4096) raw += String.fromCharCode(...bytes.subarray(i,i+4096));
  return btoa(raw).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'');
}
function raw(value, max) {
  requireValue(typeof value === 'string' && value.length > 0 && value.length <= max && /^[a-zA-Z0-9_-]+$/.test(value));
  const out = Uint8Array.from(atob(value.replaceAll('-','+').replaceAll('_','/')), c => c.charCodeAt(0));
  requireValue(b64(out) === value);
  return out;
}
function boundedString(value, prefix, max) {
  return typeof value === 'string' && value.startsWith(prefix) && value.length > prefix.length &&
    value.length <= max && !/[\u0000-\u0020\u007f]/.test(value);
}
function exactFields(value, keys) {
  return value && typeof value === 'object' && !Array.isArray(value) && same(Object.keys(value).sort(), [...keys].sort());
}

// The host must obtain these values from its trusted Matrix SDK and the live roster authority.
// Membership event IDs cover replacements. The epoch covers an intervening invite followed by a withdrawal.
export function rosterBinding(snapshot) {
  requireValue(snapshot?.encrypted === true && snapshot.group === true && snapshot.complete === true &&
    snapshot.online === true && snapshot.leaseHealthy === true && boundedString(snapshot.room,'!',255) &&
    boundedString(snapshot.epoch,'',128) && Array.isArray(snapshot.members) && snapshot.members.length === 3);
  const users = snapshot.members.map(member => {
    requireValue(member.verified === true && member.membership === 'join' && boundedString(member.id,'@',255) &&
      boundedString(member.membershipEvent,'$',255));
    return [member.id,member.membershipEvent];
  }).sort((a,b) => a[0] < b[0] ? -1 : 1);
  requireValue(new Set(users.map(([id])=>id)).size === 3);
  return [snapshot.room,snapshot.epoch,users];
}

export function groupInvitation(snapshot, caller, video, now = Date.now()) {
  const binding = rosterBinding(snapshot);
  requireValue(binding[2].some(([id])=>id === caller) && typeof video === 'boolean');
  return {version:VERSION, id:b64(crypto.getRandomValues(new Uint8Array(16))), binding, caller, video, expires:now+INVITE_MS};
}
function checkedInvite(invitation, snapshot, now) {
  requireValue(exactFields(invitation,['version','id','binding','caller','video','expires']) &&
    invitation.version === VERSION && raw(invitation.id,22).length === 16 &&
    typeof invitation.video === 'boolean' && Number.isSafeInteger(invitation.expires) &&
    invitation.expires > now && invitation.expires <= now+INVITE_MS+10_000 &&
    same(invitation.binding,rosterBinding(snapshot)) && invitation.binding[2].some(([id])=>id===invitation.caller));
  return [VERSION,invitation.id,invitation.binding,invitation.caller,invitation.video,invitation.expires];
}
export function checkedRoomInvitation(event, snapshot, now = Date.now()) {
  requireValue(event?.verified === true && event.encrypted === true && event.room === snapshot.room &&
    event.sender === event.content?.caller);
  checkedInvite(event.content,snapshot,now);
  return structuredClone(event.content);
}

export class GroupCallSeat {
  #privateKey;
  #context;
  #seats = new Map();
  #bound = new Set();
  #edges = new Map();
  #controller = new AbortController();
  #finishing = false;
  #user;
  #device;
  #clock;
  #consent;

  // The host calls accept only from a local user's explicit Answer/Start gesture after granting the requested media.
  static async accept(inviteEvent,snapshot,self,device,consent,clock = Date.now) {
    const invitation = checkedRoomInvitation(inviteEvent,snapshot,clock());
    // Receiving video without publishing a camera is a local, explicit consent choice.
    // Never change the invitation or the three devices' authenticated call context.
    const receiveOnly = invitation.video && consent?.camera === false && consent?.receiveOnly === true;
    requireValue(invitation.binding[2].some(([id])=>id===self) && boundedString(device,'',128) &&
      consent?.microphone === true && typeof consent.stun === 'boolean' &&
      (consent.muted === undefined || typeof consent.muted === 'boolean') &&
      (receiveOnly || (consent.camera === invitation.video &&
        (consent.receiveOnly === undefined || consent.receiveOnly === false))));
    const seat = new GroupCallSeat();
    seat.#context = checkedInvite(invitation,snapshot,clock());
    seat.#user = self; seat.#device = device; seat.#clock = clock;
    seat.#consent = Object.freeze({video:consent.camera,stun:consent.stun,receiveOnly,muted:consent.muted === true});
    const keys = await crypto.subtle.generateKey({name:'ECDH',namedCurve:'P-256'},false,['deriveBits']);
    seat.#privateKey = keys.privateKey;
    const publicKey = b64(new Uint8Array(await crypto.subtle.exportKey('raw',keys.publicKey)));
    seat.#seats.set(self,[self,device,publicKey]);
    return seat;
  }

  get self() { return this.#user; }
  get room() { return this.#context[2][0]; }
  get signal() { return this.#controller.signal; }
  get mediaConsent() { return this.#consent; }
  get peers() { return this.#context[2][2].map(([id])=>id).filter(id=>id!==this.#user); }
  get ready() { return !this.signal.aborted && this.#edges.size === 2; }
  get contribution() {
    this.#active();
    return {context:structuredClone(this.#context), seat:[...this.#seats.get(this.#user)]};
  }

  #active() {
    requireValue(!this.signal.aborted, 'Call closed');
    if (this.#clock() >= this.#context[5] + (this.ready ? MAX_CALL_MS : 0)) {
      this.close(); throw new Error('Call expired');
    }
  }
  revalidate(snapshot) {
    this.#active();
    try { requireValue(same(rosterBinding(snapshot),this.#context[2]),'Group membership changed'); }
    catch (error) { this.close(); throw error; }
  }
  close() {
    if (!this.signal.aborted) this.#controller.abort();
    this.#privateKey = null;
    this.#seats.clear(); this.#bound.clear(); this.#edges.clear();
  }

  // A trusted native adapter supplies both the verified Matrix event AND the pairing chosen for this authenticated
  // homeserver user/device. Neither identity comes from the sender's self-asserted payload.
  async addVerifiedAcceptance(event, boundDevice, snapshot) {
    this.revalidate(snapshot);
    try {
      const content=event?.content;
      requireValue(event?.verified===true && event.encrypted===true && event.room===this.room &&
        exactFields(content,['context','seat']) && same(content.context,this.#context) &&
        Array.isArray(content.seat) && content.seat.length===3 && content.seat[0]===event.sender &&
        this.#context[2][2].some(([id])=>id===event.sender) && boundedString(content.seat[1],'',128) &&
        boundDevice?.user===event.sender && boundDevice.device===content.seat[1] &&
        boundDevice.publicKey===content.seat[2] && boundDevice.call===this.#context[1]);
      const [id,device,pub] = content.seat;
      const bytes = raw(pub,87);
      requireValue(bytes.length===65 && bytes[0]===4);
      await crypto.subtle.importKey('raw',bytes,{name:'ECDH',namedCurve:'P-256'},false,[]);
      this.#active();
      const previous=this.#seats.get(id);
      requireValue(!previous || same(previous,content.seat),'Conflicting device acceptance');
      requireValue(![...this.#seats.values()].some(other=>other[0]!==id && other[2]===pub),'Repeated participant key');
      this.#seats.set(id,[id,device,pub]);
      this.#bound.add(id);
      if (this.#bound.size===3 && !this.ready && !this.#finishing) {
        this.#finishing=true;
        await this.#deriveEdges();
      }
    } catch (error) { this.close(); throw error; }
  }

  async #deriveEdges() {
    const seats = this.#context[2][2].map(([id])=>this.#seats.get(id));
    const salt = await crypto.subtle.digest('SHA-256',wire([VERSION,'accepted-roster',this.#context,seats]));
    const edges = new Map();
    for (const peer of this.peers) {
      const remote = await crypto.subtle.importKey('raw',raw(this.#seats.get(peer)[2],87),
        {name:'ECDH',namedCurve:'P-256'},false,[]);
      const shared = new Uint8Array(await crypto.subtle.deriveBits({name:'ECDH',public:remote},this.#privateKey,256));
      const ikm = await crypto.subtle.importKey('raw',shared,'HKDF',false,['deriveKey']);
      shared.fill(0);
      const direction = (from,to,usage)=>crypto.subtle.deriveKey({
        name:'HKDF',hash:'SHA-256',salt,info:wire([VERSION,'signal',from,to]),
      },ikm,{name:'AES-GCM',length:256},false,[usage]);
      edges.set(peer,{tx:await direction(this.self,peer,'encrypt'),rx:await direction(peer,this.self,'decrypt'),
        sent:0,received:0,opening:false});
    }
    this.#active();
    this.#edges=edges;
    this.#privateKey=null;
  }
  #aad(from,to,sequence) { return wire([VERSION,this.#context,from,to,sequence]); }
  async seal(peer, content, snapshot) {
    this.revalidate(snapshot);
    const edge=this.#edges.get(peer);
    requireValue(edge && edge.sent<6);
    const data=wire(content);
    requireValue(data.length<=MAX_SIGNAL);
    const seq=++edge.sent;
    const iv=crypto.getRandomValues(new Uint8Array(12));
    try {
      const sealed=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:this.#aad(this.self,peer,seq)},edge.tx,data);
      this.#active();
      return {id:this.#context[1],from:this.self,to:peer,seq,nonce:b64(iv),data:b64(new Uint8Array(sealed))};
    } finally { data.fill(0); }
  }
  async open(box, snapshot) {
    this.revalidate(snapshot);
    requireValue(exactFields(box,['id','from','to','seq','nonce','data']) && box.id===this.#context[1] && box.to===this.self);
    const edge=this.#edges.get(box.from);
    requireValue(edge && !edge.opening && box.seq===edge.received+1 && box.seq<=6);
    const iv=raw(box.nonce,16), data=raw(box.data,94_000);
    requireValue(iv.length===12 && data.length>=16 && data.length<=MAX_SIGNAL+16);
    edge.opening=true;
    try {
      const clear=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv,additionalData:this.#aad(box.from,this.self,box.seq)},edge.rx,data));
      try { this.#active(); const value=JSON.parse(utf8.decode(clear)); edge.received++; return value; }
      finally { clear.fill(0); }
    } finally { edge.opening=false; }
  }
}
