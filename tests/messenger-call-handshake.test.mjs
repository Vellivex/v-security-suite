import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import vm from 'node:vm';

const script = await readFile(new URL(
  '../apps/messenger/android/app/src/main/assets/messenger-call/controls.js', import.meta.url), 'utf8');
const label = 'vellivex-call-events-v1';

// The callers have separate realms, as the actual WebViews do. Deliver only messages sent
// after the remote listener exists. The scheduler makes lost greetings deterministic.
function fixture() {
  const tasks = new Map();
  let now = 0, id = 0;
  function tick() {
    const first = [...tasks.values()].sort((a,b) => a.time - b.time)[0];
    if (!first) return false;
    tasks.delete(first.id);
    now = first.time;
    first.callback();
    return true;
  }
  function drain() {
    for (let n = 0; tick(); n++) assert.ok(n < 20, 'greeting retries must stop');
  }
  function phone(offerer, seat = 0) {
    const events = [], wire = [], window = {};
    vm.runInNewContext(script, {window, performance:{now:()=>now},
      setTimeout(callback, delay) {
        assert.ok(delay > 0 && delay < 8000, 'retries must be delayed and bounded');
        tasks.set(++id, {id, callback, time:now+delay});
        return id;
      },
      clearTimeout(timer) { tasks.delete(timer); }});
    const controls = window.VellivexCallControls;
    const channel = {label, readyState:'connecting', bufferedAmount:0,
      send(value) {
        wire.push(value);
        channel.other?.onmessage?.({data:value});
      },
      close() { channel.readyState = 'closed'; channel.onclose?.(); }};
    const pc = {createDataChannel(name) { assert.equal(name,label); return channel; }};
    controls.attach(pc,offerer,seat,(index,event)=>events.push([index,event]));
    return {channel, pc, controls, events, wire};
  }
  return {phone, tick, drain, tasks};
}

test('a remote channel already open at bind recovers a hello lost before its listener', () => {
  const {phone,drain,tasks} = fixture();
  const a = phone(true), b = phone(false,1);
  a.channel.other = b.channel;
  b.channel.other = a.channel;
  a.channel.readyState = b.channel.readyState = 'open';
  a.channel.onopen();
  assert.deepEqual(a.wire,['hello']);
  assert.deepEqual(a.events,[]);
  // No open event follows the remote datachannel callback on this schedule.
  b.pc.ondatachannel({channel:b.channel});
  assert.deepEqual(b.wire,['hello']);
  drain();
  assert.deepEqual(a.events,[[0,'ready']]);
  assert.deepEqual(b.events,[[1,'ready']]);
  assert.equal(tasks.size,0);
  assert.ok(a.wire.length <= 3 && b.wire.length <= 3);
  for (let i=0;i<12;i++) {
    a.channel.onopen();
    b.channel.onmessage({data:'hello'});
  }
  assert.equal(tasks.size,0);
  a.controls.share('heart');
  b.controls.share('up');
  assert.deepEqual(b.events,[[1,'ready'],[1,'heart']]);
  assert.deepEqual(a.events,[[0,'ready'],[0,'up']]);
});

test('opening a silent transport never implies readiness, and a late legacy hello gets one reply', () => {
  const {phone,drain,tasks} = fixture();
  const a = phone(true);
  a.channel.readyState='open';
  a.channel.onopen();
  a.channel.onopen();
  a.channel.onmessage({data:'up'});
  a.channel.onmessage({data:'ready'});
  a.controls.share('wave');
  drain();
  const probes = a.wire.length;
  assert.ok(probes > 1 && probes <= 6);
  assert.ok(a.wire.every(x=>x==='hello'));
  assert.deepEqual(a.events,[]);
  for (let i=0;i<40;i++) a.channel.onmessage({data:'hello'});
  drain();
  assert.equal(a.wire.length, probes+1);
  assert.deepEqual(a.events,[[0,'ready']]);
  assert.equal(tasks.size,0);
});

test('a temporarily unsendable greeting cannot unlock a seat or outlive a closed channel', () => {
  const {phone,tick,drain,tasks}=fixture();
  const a=phone(true);
  a.channel.bufferedAmount=1024;
  a.channel.readyState='open';
  a.channel.onopen();
  a.channel.onmessage({data:'hello'});
  assert.deepEqual(a.events,[]);
  a.channel.bufferedAmount=0;
  assert.ok(tick());
  assert.deepEqual(a.wire,['hello']);
  assert.deepEqual(a.events,[[0,'ready']]);
  a.channel.close();
  a.channel.onmessage({data:'hello'});
  a.channel.onopen();
  drain();
  assert.deepEqual(a.events,[[0,'ready'],[0,'left']]);
  assert.deepEqual(a.wire,['hello']);
  const b=phone(true);
  b.channel.readyState='open';
  b.channel.onopen();
  assert.ok(tasks.size > 0);
  b.channel.close();
  assert.equal(tasks.size,0);
  drain();
  assert.deepEqual(b.wire,['hello']);
  assert.deepEqual(b.events,[]);
});

test('a greeting before open waits for a live local send and never replays a gesture', () => {
  const {phone,drain}=fixture();
  const b=phone(false,1);
  b.pc.ondatachannel({channel:b.channel});
  b.channel.onmessage({data:'hello'});
  b.channel.onmessage({data:'clap'});
  assert.deepEqual(b.events,[]);
  b.channel.readyState='open';
  b.channel.onopen();
  drain();
  assert.deepEqual(b.events,[[1,'ready']]);
  assert.deepEqual(b.wire,['hello']);
  b.channel.close();
  let replaced=[];
  const channel={label,readyState:'open',bufferedAmount:0,send:x=>replaced.push(x)};
  b.pc.ondatachannel({channel});
  b.channel.onmessage({data:'hello'});
  b.channel.onmessage({data:'clap'});
  assert.deepEqual(b.events,[[1,'ready'],[1,'left']]);
  channel.onmessage({data:'hello'});
  drain();
  assert.deepEqual(b.events,[[1,'ready'],[1,'left'],[1,'ready']]);
  assert.ok(replaced.length <= 3);
});
