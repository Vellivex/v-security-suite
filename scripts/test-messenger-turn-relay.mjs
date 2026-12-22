// A local coturn fixture for the two-browser media test. Only loopback interfaces accept traffic.
import {spawn} from 'node:child_process';
import {randomBytes, createHmac, randomInt} from 'node:crypto';
import {mkdtemp, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import net from 'node:net';
import {setTimeout as sleep} from 'node:timers/promises';

const group=process.argv.includes('--group');
const probeMode=process.argv.includes('--probe');
// Repeat the direct-call cases with the trial's two transports and bounded
// allocations. With --tcp-fallback coturn accepts TCP clients only.
const tcpFallback=process.argv.includes('--tcp-fallback');
const mixed=tcpFallback || process.argv.includes('--mixed');
if(mixed && (group || probeMode)) throw Error('Transport checks require direct calls.');
// A previous context's TURN allocations can outlive its browser. Give
// each independent case a clean bounded server. A call, its two peers and
// the entire ICE restart always share one server and one set of quotas.
const cases=group || probeMode ? [''] : ['voice','video','caller','recipient'];
if(mixed && !tcpFallback) cases.push('pair','pair-udp-tcp','pair-tcp-udp',
  'both-silent','caller-silent','recipient-silent','caller-outage','recipient-outage');
for(const scenario of cases) await runFixture(scenario);

async function runFixture(scenario) {
  const work=await mkdtemp(join(tmpdir(),'vellivex-turn-'));
  const secret=randomBytes(32).toString('hex');
  const probe=net.createServer();
  await new Promise((resolve,reject)=>probe.once('error',reject).listen(0,'127.0.0.1',resolve));
  const port=probe.address().port;
  await new Promise(resolve=>probe.close(resolve));
  const minPort=randomInt(49152,64000);
  const config=join(work,'turn.conf');
  await writeFile(config,[
    'listening-ip=127.0.0.1','relay-ip=127.0.0.1','listening-port='+port,'min-port='+minPort,'max-port='+(minPort+24),
    'realm=messenger.test','use-auth-secret','static-auth-secret='+secret,'no-tls','no-dtls','no-cli','no-tcp-relay',
    'no-multicast-peers','allow-loopback-peers',mixed?'total-quota=8':'total-quota=12','user-quota=4','relay-threads=1',
    ...(tcpFallback?['no-udp']:[]),
    ...(mixed?['max-bps=96000','bps-capacity=1000000','max-allocate-lifetime=600']:[]),
    'pidfile='+join(work,'turn.pid'),'log-file='+join(work,'turn.log'),'simple-log',
  ].join('\n')+'\n',{mode:0o600});
  const child=spawn(process.env.TURN_EXECUTABLE||'turnserver',['-c',config],{stdio:'ignore'});
  const closed=new Promise(resolve=>{child.once('error',resolve);child.once('exit',resolve);});
  try {
    let ready=false;
    for(let attempt=0;attempt<60&&!ready;attempt++){
      ready=await new Promise(resolve=>{
        const socket=net.connect(port,'127.0.0.1');
        socket.once('connect',()=>{socket.destroy();resolve(true);});
        socket.once('error',()=>resolve(false));
      });
      if(!ready)await sleep(100);
      if(child.exitCode!==null)break;
    }
    if(!ready)throw Error('Local coturn could not start.');
    const accounts=Array.from({length:group?3:2},()=>{
      const username=Math.floor(Date.now()/1000)+600+':'+randomBytes(8).toString('hex');
      const urls=['turn:127.0.0.1:'+port+'?transport=udp'];
      if(mixed)urls.push('turn:127.0.0.1:'+port+'?transport=tcp');
      return {urls,username,
        credential:createHmac('sha1',secret).update(username).digest('base64')};
    });
    const file=join(work,'local-credentials.json');
    await writeFile(file,JSON.stringify(accounts),{mode:0o600});
    const script=probeMode?'test-messenger-relay-probe.mjs':group?'test-messenger-group-call.mjs':'test-messenger-call-webrtc.mjs';
    const test=spawn(process.execPath,[new URL(script,import.meta.url).pathname],{
      env:{...process.env,MESSENGER_LOCAL_TURN_FIXTURE:file,MESSENGER_TEST_TURN_TCP_ONLY:tcpFallback?'1':'0',
        MESSENGER_TEST_TURN_CASE:scenario},stdio:'inherit',
    });
    const code=await new Promise((resolve,reject)=>{test.once('error',reject);test.once('exit',resolve);});
    if(code!==0)throw Error('Relay-only browser media check failed.');
  } finally {
    if(child.pid && child.exitCode===null)child.kill();
    await closed;
    await rm(work,{recursive:true,force:true});
  }
}
