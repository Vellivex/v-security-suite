// Private synthetic conference. No Vellivex user, production server or signing key is used.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, createHmac, randomBytes } from 'node:crypto';
import { createSocket } from 'node:dgram';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { networkInterfaces, tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from 'playwright';

const capacity = 20;
const room = 'fixture-' + randomBytes(8).toString('hex');
let apiKey, apiSecret;
const mediaKey = Array.from(randomBytes(32));
const scratch = await mkdtemp(join(tmpdir(), 'vellivex-conference-'));
const pages = new Map();
let sfu, browser, website;

function token(identity, grants) {
    const now = Math.floor(Date.now() / 1000);
    const json = value => Buffer.from(JSON.stringify(value)).toString('base64url');
    const data = json({ alg: 'HS256', typ: 'JWT' }) + '.' +
        json({ iss: apiKey, sub: identity, nbf: now - 5, exp: now + 1200, video: grants });
    return data + '.' + createHmac('sha256', apiSecret).update(data).digest('base64url');
}

async function localPorts() {
    const tcp = createServer();
    tcp.listen(0, '127.0.0.1');
    await once(tcp, 'listening');
    const udp = createSocket('udp4');
    udp.bind(0, '127.0.0.1');
    await once(udp, 'listening');
    const ports = [tcp.address().port, udp.address().port];
    await Promise.all([new Promise(resolve => tcp.close(resolve)), new Promise(resolve => udp.close(resolve))]);
    return ports;
}

async function startServer() {
    const [port, udp] = await localPorts();
    const prepare = fileURLToPath(new URL('../loopback.py', import.meta.url));
    execFileSync('python3', [prepare, scratch, '--port', String(port), '--tcp-port', '0', '--udp-port', String(udp)]);
    const configFile = join(scratch, 'livekit.yaml');
    if (process.env.VELLIVEX_ISOLATED_TEST_NIC === '1') {
        const interfaces = networkInterfaces();
        assert.deepEqual(Object.keys(interfaces).sort(), ['eth0', 'lo']);
        assert(interfaces.eth0.some(address => address.family === 'IPv4' && address.address === '192.0.2.1'));
        const config = JSON.parse(await readFile(configFile, 'utf8'));
        config.rtc.node_ip = '192.0.2.1';
        config.rtc.ips.includes = ['192.0.2.1/32'];
        await writeFile(configFile, JSON.stringify(config));
    }

    [apiKey, apiSecret] = await Promise.all(['api-key', 'api-secret'].map(name => readFile(join(scratch, name), 'utf8')));
    sfu = spawn(process.env.LIVEKIT_SERVER || 'livekit-server', ['--config', configFile], { stdio: ['ignore', 'pipe', 'pipe'] });
    let spawnError;
    let details = '';
    for (const stream of [sfu.stdout, sfu.stderr]) stream.on('data', chunk => { details = (details + chunk.toString()).slice(-1500); });
    sfu.once('error', err => { spawnError = err; });
    const origin = 'http://127.0.0.1:' + port;
    for (let i = 0; i < 120; i++) {
        if (spawnError) throw spawnError;
        if (sfu.exitCode !== null) throw Error('The loopback SFU exited before startup: ' + details.replaceAll(apiSecret, '[removed]').replaceAll(apiKey, '[removed]'));
        try { if ((await fetch(origin)).ok) return origin; } catch {}
        await delay(100);
    }
    throw Error('Loopback SFU did not start');
}

async function serveClients() {
    const dist = process.env.LIVEKIT_CLIENT_DIST;
    assert(dist, 'Set LIVEKIT_CLIENT_DIST to the dist directory of livekit-client 2.23.0');
    const files = new Map([['/', ['text/html', '<!doctype html><meta charset=utf-8><script src="/sdk.js"></script><script src="/fixture.js"></script>']],
        ['/fixture.js', ['text/javascript', await readFile(new URL('./media-client.js', import.meta.url))]]]);
    for (const [route, name, digest] of [
        ['/sdk.js', 'livekit-client.umd.js', 'fb646f2260d84f91238d0a2dc10726c456631d6a26c7cafc43cfee5959b4d31d'],
        ['/worker.js', 'livekit-client.e2ee.worker.js', '1f24fcb70cac98f0dd75b5b076f5f2acdd05b0cd81b1f6d62401817bb161d8a5'],
    ]) {
        const bytes = await readFile(join(dist, name));
        assert.equal(createHash('sha256').update(bytes).digest('hex'), digest, name);
        files.set(route, ['text/javascript', bytes]);
    }
    website = createServer((req, res) => {
        const resource = files.get(req.url);
        if (!resource) { res.writeHead(404).end(); return; }
        res.writeHead(200, { 'content-type': resource[0] }).end(resource[1]);
    });
    website.listen(0, '127.0.0.1');
    await once(website, 'listening');
    return 'http://127.0.0.1:' + website.address().port;
}

async function assertDecoded(roster, cameras) {
    const deadline = Date.now() + 120000;
    let last;
    while (Date.now() < deadline) {
        last = await Promise.all(roster.map(async (identity, i) => {
            const media = await pages.get(identity).evaluate(() => phone.decoded());
            const missing = roster.filter(peer => peer !== identity && !media.speakers.includes(peer));
            const videoPeer = roster[(i + 1) % roster.length];
            return { identity, missing: missing.length, video: media.cameras.includes(videoPeer) };
        }));
        if (last.every(endpoint => endpoint.missing === 0 && (!cameras || endpoint.video))) return;
        await delay(1500);
    }
    throw Error('Real decoded media check timed out: ' + JSON.stringify(last));
}

try {
    const origin = await startServer();
    const rpc = async (method, body) => {
        const response = await fetch(origin + '/twirp/livekit.RoomService/' + method, {
            method: 'POST', headers: { Authorization: 'Bearer ' + token('fixture-admin', {
                roomCreate: true, roomList: true, roomAdmin: true, room,
            }), 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        });
        assert(response.ok, 'Private room service ' + method + ' returned ' + response.status);
        return response.json();
    };
    const created = await rpc('CreateRoom', { name: room, maxParticipants: capacity, emptyTimeout: 90 });
    assert.equal(Number(created.maxParticipants ?? created.max_participants), capacity);
    const localSite = await serveClients();
    browser = await chromium.launch({ executablePath: process.env.CHROME_EXECUTABLE || undefined,
        args: ['--allow-loopback-in-peer-connection', '--disable-features=WebRtcHideLocalIpsWithMdns', '--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling',
            '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows', '--renderer-process-limit=4'] });
    const context = await browser.newContext();
    const identities = Array.from({ length: capacity + 1 }, (_, i) => 'member-' + i);
    for (const identity of identities) {
        const page = await context.newPage();
        await page.goto(localSite);
        pages.set(identity, page);
    }
    const enter = identity => pages.get(identity).evaluate(async ({ url, ticket, key }) => {
        try {
            await phone.join(url, ticket, key);
        } catch {
            throw Error('SFU join failed: ' + JSON.stringify(window.iceDiagnostics));
        }
    }, { url: origin.replace('http:', 'ws:'), key: mediaKey,
        ticket: token(identity, { roomJoin: true, room, canSubscribe: true, canPublish: true,
            canPublishData: false, canPublishSources: ['camera', 'microphone'] }) });
    console.log('Private SFU room and 21 browser clients ready.');
    const roster = identities.slice(0, capacity - 1);
    for (let i = 0; i < roster.length; i += 3) await Promise.all(roster.slice(i, i + 3).map(enter));
    const contenders = identities.slice(capacity - 1);
    const race = await Promise.allSettled(contenders.map(enter));
    assert.equal(race.filter(item => item.status === 'fulfilled').length, 1, 'Only one final seat should be admitted');
    const winner = contenders[race.findIndex(item => item.status === 'fulfilled')];
    const waiting = contenders.find(identity => identity !== winner);
    const occupants = await rpc('ListParticipants', { room });
    assert.deepEqual(new Set(occupants.participants.map(p => p.identity)), new Set([...roster, winner]));
    await pages.get(winner).evaluate(() => phone.hangup());
    for (let i = 0; i < 50; i++) {
        if ((await rpc('ListParticipants', { room })).participants.length === capacity - 1) break;
        await delay(100);
    }
    await pages.get(waiting).evaluate(async () => { await phone.hangup(); window.phone = new TestPhone(); });
    await enter(waiting);
    roster.push(waiting);
    assert.deepEqual(new Set((await rpc('ListParticipants', { room })).participants.map(p => p.identity)), new Set(roster));
    console.log('PASS: twenty admitted, simultaneous final-seat contention, waiting member admitted after departure.');
    await Promise.all(roster.map((id, i) => pages.get(id).evaluate(peer => phone.selectSpeakers(peer), roster[(i + 1) % capacity])));
    for (let i = 0; i < capacity; i += 3) {
        await Promise.all(roster.slice(i, i + 3).map((id, j) => pages.get(id).evaluate(index => phone.microphone(index), i + j)));
    }
    await assertDecoded(roster, false);
    console.log('PASS: twenty encrypted microphones, each listener decoded the other nineteen speakers (380 directions).');
    for (let i = 0; i < capacity; i += 3) {
        await Promise.all(roster.slice(i, i + 3).map((id, j) => pages.get(id).evaluate(index => phone.camera(index), i + j)));
    }
    await assertDecoded(roster, true);
    console.log('PASS: twenty encrypted cameras, every camera decoded on a different listener while all audio remained connected.');
} finally {
    await browser?.close();
    website?.close();
    if (sfu && sfu.exitCode === null && sfu.pid) {
        const ended = once(sfu, 'exit');
        sfu.kill('SIGTERM');
        await Promise.race([ended, delay(2500)]);
        if (sfu.exitCode === null) sfu.kill('SIGKILL');
    }
    await rm(scratch, { recursive: true, force: true });
}
