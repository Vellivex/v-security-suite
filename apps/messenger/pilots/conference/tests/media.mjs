// Private synthetic conference. No Vellivex user, production server or signing key is used.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, createHmac, randomBytes } from 'node:crypto';
import { createSocket } from 'node:dgram';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { connect } from 'node:net';
import { networkInterfaces, tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from 'playwright';

const capacity = 20;
const room = 'fixture-' + randomBytes(8).toString('hex');
let apiKey, apiSecret;
// No media is published until the selected participants have their individual
// keys from the release implementation. Test identities and media are synthetic.
async function installKeys(roster, waiting) {
    const replacement = Number(waiting.replace('member-', ''));
    assert([19, 20].includes(replacement));
    const folder = fileURLToPath(new URL('.', import.meta.url));
    let rings;
    try {
        const bytes = execFileSync(process.env.JAVA_BIN, [
            '-cp', process.env.TEST_CLASSES, 'com.vellivex.messenger.ConferenceCheckKt',
            process.env.TEST_PYTHON, String(replacement),
        ], { cwd: folder, timeout: 95000, stdio: ['ignore', 'pipe', 'inherit'],
            env: { ...process.env, VELLIVEX_MEDIA_PIPE: 'synthetic' } });
        try { rings = JSON.parse(bytes.toString('utf8')); }
        finally { bytes.fill(0); }
    } catch { throw Error('The isolated Android key exchange did not complete.'); }
    function valid(rows) {
        return Object.keys(rows).length === capacity && roster.every(id => Object.hasOwn(rows, id));
    }
    assert(valid(rings), 'Key recipients differ from the actual SFU occupants.');
    assert(new Set(roster.map(id => rings[id][id])).size === capacity, 'Each sender needs a different key.');
    for (const receiver of roster) {
        const ring = rings[receiver];
        assert(valid(ring) && roster.every(sender => ring[sender] === rings[sender][sender]),
            'A listener lacks the verified sender material.');
    }
    await Promise.all(roster.map(id => pages.get(id).evaluate(ring => phone.keyProvider.load(ring), rings[id])));
    rings = null;
    console.log('PASS individual sender keys installed by 20 admitted browsers. No shared room key.');
}
const scratch = await mkdtemp(join(tmpdir(), 'vellivex-conference-'));
const pages = new Map();
const browsers = [];
let sfu, website, turn;
const relayMode = process.env.VELLIVEX_RELAY_TEST === '1';
const turnSecret = randomBytes(32).toString('hex');

// This synthetic service is only available in the test's private network namespace.
// The signalling and administration endpoints stay bound to loopback.
async function startRelay() {
    const address = '192.0.2.2';
    assert.equal(process.env.VELLIVEX_ISOLATED_TEST_NIC, '1');
    assert(networkInterfaces().eth0.some(a => a.address === address));
    // sysfs may belong to the parent mount namespace. Netlink reports the
    // interface in this process's network namespace, including its actual type.
    const devices = JSON.parse(execFileSync('ip', ['-json', '-details', 'link', 'show']));
    assert.deepEqual(devices.map(d => d.ifname).sort(), ['eth0', 'lo']);
    const description = JSON.parse(execFileSync('ip', ['-json', '-details', 'link', 'show', 'dev', 'eth0']));
    assert.equal(description.length, 1);
    assert.equal(description[0]?.linkinfo?.info_kind, 'dummy');
    const config = join(scratch, 'relay.conf');
    await writeFile(config, [
        'listening-ip=' + address, 'relay-ip=' + address, 'listening-port=3478',
        'min-port=58000', 'max-port=58255', 'total-quota=128', 'user-quota=6',
        'realm=conference.test', 'use-auth-secret', 'static-auth-secret=' + turnSecret,
        'no-tls', 'no-dtls', 'no-cli', 'no-tcp-relay', 'no-multicast-peers',
        'relay-threads=2', 'pidfile=' + join(scratch, 'relay.pid'),
        'log-file=' + join(scratch, 'relay.log'), 'simple-log',
    ].join('\n') + '\n', { mode: 0o600 });
    turn = spawn('turnserver', ['-c', config], { stdio: 'ignore' });
    let error = false;
    turn.on('error', () => { error = true; });
    for (let i = 0; i < 60; i++) {
        if (error || turn.exitCode !== null) break;
        if (await new Promise(resolve => {
            const probe = connect(3478, address);
            probe.once('connect', () => { probe.destroy(); resolve(true); });
            probe.once('error', () => resolve(false));
        })) return;
        await delay(100);
    }
    throw Error('Isolated relay unavailable');
}

function transport(id) {
    // Both contenders use the same transport so the final roster has ten of each.
    return Math.min(19, Number(id.split('-')[1])) % 2 ? 'tcp' : 'udp';
}

function credentials(id) {
    const username = Math.floor(Date.now() / 1000) + 1200 + ':' + randomBytes(10).toString('hex');
    return { urls: ['turn:192.0.2.2:3478?transport=' + transport(id)], username,
        credential: createHmac('sha1', turnSecret).update(username).digest('base64') };
}

async function requireRelays(roster, phase) {
    assert.equal(roster.length, capacity);
    assert.equal(new Set(roster).size, capacity);
    const deadline = performance.now() + 15000;
    for (let attempt = 0; ; attempt++) {
        const routes = await Promise.all(roster.map(id => pages.get(id).evaluate(() => phone.selectedRelays())));
        routes.forEach(({ chosen }, i) => {
            assert(chosen.length && chosen.every(value => value === transport(roster[i])),
                'Connection did not use the requested relay transport.');
        });
        assert.equal(routes.filter(r => r.chosen[0] === 'tcp').length, 10);
        assert.equal(routes.filter(r => r.chosen[0] === 'udp').length, 10);
        assert(performance.now() < deadline, 'Relay confirmation timed out at ' + phase);
        if (routes.every(r => r.checking === false)) {
            if (attempt) console.log('Confirmed previously pending relay checks at', phase, 'after', attempt, 'resamples.');
            break;
        }
        // Never accept an in-progress pair, retry an error or replace a pending pair.
        // Only an otherwise valid relay check may settle within this fixed window.
        assert(attempt < 60, 'A selected relay pair did not reach succeeded at ' + phase);
        if (attempt === 0) console.log('Awaiting relay confirmation at', phase, 'for', routes.filter(r => r.checking).length, 'browsers.');
        await delay(250);
    }
    console.log('PASS all 20 clients used only relay candidates. Ten used UDP and ten used TCP.');
}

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

async function readReceivers(roster) {
    return Promise.all(roster.map(id => pages.get(id).evaluate(() => phone.decoded())));
}

function heardDirections(roster, current, talking, baseline) {
    let found = 0;
    for (let i = 0; i < roster.length; i++) {
        const before = new Map((baseline?.[i].audio || []).map(([id, samples, energy]) => [id, [samples, energy]]));
        const heard = new Set();
        for (const [peer, samples, energy] of current[i].audio) {
            if (peer === roster[i] || !talking.includes(peer)) continue;
            const [priorSamples, priorEnergy] = before.get(peer) || [0, 0];
            if (samples > priorSamples && energy > priorEnergy + 0.000001) heard.add(peer);
        }
        found += heard.size;
    }
    return found;
}

async function observe(roster, check, timeout) {
    const deadline = Date.now() + timeout;
    let last;
    do {
        last = await readReceivers(roster);
        if (check(last)) return { passed: true, last };
        await delay(1200);
    } while (Date.now() < deadline);
    return { passed: false, last };
}

function logCounts(label, snapshots) {
    console.log(label, JSON.stringify(snapshots.map(item => item.counts)));
}

function combinePayload(windows) {
    assert.equal(windows.length, capacity);
    const totals = {};
    let totalBytes = 0, totalBps = 0;
    for (const field of ['audio_rx', 'audio_tx', 'video_rx', 'video_tx']) {
        let bytes = 0, bps = 0, activeReports = 0;
        for (const sample of windows) {
            const row = sample.totals[field];
            assert(Number.isSafeInteger(row.bytes) && row.bytes > 0 &&
                Number.isFinite(row.bps) && row.bps > 0 &&
                Number.isSafeInteger(row.activeReports) && row.activeReports > 0,
                'Incomplete browser RTP payload for ' + field);
            bytes += row.bytes;
            bps += row.bps;
            activeReports += row.activeReports;
        }
        totals[field] = { bytes, bps: Math.round(bps), activeReports };
        totalBytes += bytes;
        totalBps += bps;
    }
    const minMs = Math.min(...windows.map(item => item.minMs));
    const maxMs = Math.max(...windows.map(item => item.maxMs));
    assert(minMs >= 9000 && maxMs <= 30000 && maxMs >= minMs);
    assert(Number.isSafeInteger(totalBytes) && Number.isSafeInteger(Math.round(totalBps)));
    return { mode: relayMode ? 'relay' : 'direct', browsers: capacity,
        minMs: Math.floor(minMs), maxMs: Math.ceil(maxMs), ...totals,
        browserAggregate: { bytes: totalBytes, bps: Math.round(totalBps) } };
}

// Hold subscriptions fixed between snapshots. All 20 test browsers publish a
// 96x64 marker at 5 fps and a tone, and subscribe to 19 voices and one camera.
async function measurePayload(roster) {
    assert.equal(new Set(roster).size, capacity);
    if (relayMode) await requireRelays(roster, 'payload start');
    await Promise.all(roster.map(id => pages.get(id).evaluate(() => phone.beginPayloadWindow())));
    await delay(10000);
    const reports = await Promise.all(roster.map(id =>
        pages.get(id).evaluate(() => phone.finishPayloadWindow())));
    if (relayMode) await requireRelays(roster, 'payload end');
    return combinePayload(reports);
}

// All 20 publish throughout. Each listener selects one camera at a time.
// Count a direction only after seeing both phases on the intended remote track.
async function checkCameraRotation(roster) {
    const n = roster.length;
    const seen = new Set();
    for (let offset = 1; offset < n; offset++) {
        const targets = roster.map((_, i) => (i + offset) % n);
        const phases = new Uint8Array(n);
        await Promise.all(roster.map((id, i) =>
            pages.get(id).evaluate(peer => phone.switchCamera(peer), roster[targets[i]])));
        const deadline = Date.now() + 45000;
        while (Date.now() < deadline && phases.some(mask => mask !== 3)) {
            await Promise.all(roster.map(async (id, i) => {
                if (phases[i] === 3) return;
                const marker = await pages.get(id).evaluate(() => phone.cameraMarker());
                if (!marker) return;
                assert.equal(marker.seat, targets[i] + 1, 'The decoded camera belongs to another speaker');
                phases[i] |= 1 << marker.phase;
                if (phases[i] === 3) seen.add(i + ':' + targets[i]);
            }));
            if (phases.some(mask => mask !== 3)) await delay(210);
        }
        console.log('Verified camera rotation', offset, 'of', n - 1, 'with', seen.size, 'directions');
        assert.equal(seen.size, n * offset, 'Missing moving camera. Phase masks ' + phases.join(','));
    }
    assert.equal(seen.size, n * (n - 1));
    console.log('PASS all 380 directed camera switches showed both phases of the intended encrypted video source.');
}

async function speak(roster, talking) {
    await Promise.all(roster.map(id => pages.get(id).evaluate(enabled => phone.setTalking(enabled), talking.includes(id))));
}

async function checkMicrophoneControl(roster) {
    // The first two seats use UDP and TCP respectively in the relay trial.
    // Both oscillators keep producing sound. One remains audible as a control
    // so a dead connection or a stalled mixer cannot masquerade as a mute.
    const pair = roster.slice(0, 2);
    const listeners = roster.length - 1;
    await speak(roster, pair);
    const baseline = await readReceivers(roster);
    const initial = await observe(roster, current =>
        heardDirections(roster, current, pair, baseline) === 2 * listeners, 30000);
    assert(initial.passed, 'Both test microphones must be audible before muting');

    for (const id of pair) {
        const other = pair.filter(peer => peer !== id);
        const receivers = roster.filter(peer => peer !== id);
        const everyone = async muted => {
            const states = await Promise.all(receivers.map(peer =>
                pages.get(peer).evaluate(sender => phone.peerMuted(sender), id)));
            return states.length === listeners && states.every(value => value === muted);
        };
        const change = async muted => {
            await pages.get(id).evaluate(value => phone.muteMicrophone(value), muted);
            const deadline = Date.now() + 20000;
            do {
                if (await everyone(muted)) return;
                await delay(250);
            } while (Date.now() < deadline);
            assert.fail('All peers must see the microphone change, muted=' + muted);
        };
        assert(await everyone(false), 'An initial microphone subscription was missing');
        await change(true);
        // Drain buffers and possible decoder concealment before measuring silence.
        await delay(2000);
        const quiet = await readReceivers(roster);
        await delay(2200);
        const control = await observe(roster, current =>
            heardDirections(roster, current, other, quiet) === listeners, 15000);
        assert(control.passed, 'Control microphone failed during mute');
        assert(await everyone(true), 'Mute did not persist for the measurement');
        assert.equal(heardDirections(roster, control.last, [id], quiet), 0, 'Muted audio leaked to a listener');
        await change(false);
        const resumed = await readReceivers(roster);
        const audible = await observe(roster, current =>
            heardDirections(roster, current, [id], resumed) === listeners, 30000);
        assert(audible.passed, 'Fresh audio did not resume at every other seat');
        assert(await everyone(false), 'A peer retained the mute state after resuming');
    }
    console.log('PASS microphone mute, silence with active control and resumed encrypted audio on 38 paths.');
}

try {
    const origin = await startServer();
    if (relayMode) await startRelay();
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
    const identities = Array.from({ length: capacity + 1 }, (_, i) => 'member-' + i);
    // A single headless browser shares its output resources across all tabs.
    // Distribute the twenty independent rooms across five browser processes.
    for (let i = 0; i < 5; i++) {
        browsers.push(await chromium.launch({ executablePath: process.env.CHROME_EXECUTABLE || undefined,
            args: ['--allow-loopback-in-peer-connection', '--disable-features=WebRtcHideLocalIpsWithMdns',
                '--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling',
                '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows'] }));
    }
    for (const [i, identity] of identities.entries()) {
        const page = await browsers[i % browsers.length].newPage();
        await page.goto(localSite);
        pages.set(identity, page);
    }
    const enter = identity => pages.get(identity).evaluate(async ({ url, ticket, relay }) => {
        try {
            await phone.join(url, ticket, relay);
        } catch {
            throw Error('SFU join failed: ' + JSON.stringify(window.iceDiagnostics));
        }
    }, { url: origin.replace('http:', 'ws:'), relay: relayMode ? credentials(identity) : null,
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
    await installKeys(roster, waiting);
    await Promise.all(roster.map((id, i) => pages.get(id).evaluate(peer => phone.selectSpeakers(peer), roster[(i + 1) % capacity])));
    for (let i = 0; i < capacity; i += 3) {
        await Promise.all(roster.slice(i, i + 3).map((id, j) => pages.get(id).evaluate(index => phone.microphone(index), i + j)));
    }
    const allDirections = capacity * (capacity - 1);
    const allTalking = await observe(roster, current => heardDirections(roster, current, roster) === allDirections, 45000);
    // WebRTC can select a candidate pair before it has finished its first
    // connectivity check. Require a completed exchange before inspecting stats.
    if (relayMode) await requireRelays(roster, 'initial audio');
    const sources = await Promise.all(roster.map(id => pages.get(id).evaluate(() => phone.outgoingAudio())));
    console.log('Publishing twenty real audio sources:', JSON.stringify(sources));
    logCounts('Encrypted audio while twenty sources spoke:', allTalking.last);
    if (allTalking.passed) console.log('PASS: twenty encrypted microphones, each listener decoded the other nineteen speakers (380 directions).');

    // Test every camera independently of audio convergence to keep both results.
    for (let i = 0; i < capacity; i += 3) {
        await Promise.all(roster.slice(i, i + 3).map((id, j) => pages.get(id).evaluate(index => phone.camera(index), i + j)));
    }
    const allCameras = await observe(roster, current =>
        current.every((endpoint, i) => endpoint.cameras.includes(roster[(i + 1) % capacity])), 90000);
    const cameraCount = allCameras.last.filter((e, i) => e.cameras.includes(roster[(i + 1) % capacity])).length;
    console.log('Encrypted camera publishers decoded by a different listener:', cameraCount, '/', capacity);
    if (allCameras.passed) console.log('PASS: twenty encrypted cameras, every camera decoded on a different listener.');

    // Defer a failed measurement until after the remaining media and relay checks.
    let payload, measurementError;
    try {
        payload = await measurePayload(roster);
    } catch (error) {
        measurementError = error;
    }
    await checkCameraRotation(roster);
    await checkMicrophoneControl(roster);
    // Differentiate an all-talk mixer limit from a caller who cannot be heard.
    // Each window requires new energy and new decoded samples from each selected
    // speaker at all nineteen other callers while all twenty remain connected.
    let verified = 0;
    for (let i = 0; i < roster.length; i += 4) {
        const talking = roster.slice(i, i + 4);
        await speak(roster, []);
        await delay(1400);
        const baseline = await readReceivers(roster);
        await speak(roster, talking);
        const target = talking.length * (capacity - 1);
        const window = await observe(roster, current =>
            heardDirections(roster, current, talking, baseline) === target, 30000);
        const positive = heardDirections(roster, window.last, talking, baseline);
        verified += positive;
        console.log('Decoded encrypted speaker window', i / 4 + 1, positive, '/', target);
        if (!window.passed) logCounts('Receiver counts for the incomplete speaker window:', window.last);
    }
    assert.deepEqual(new Set((await rpc('ListParticipants', { room })).participants.map(p => p.identity)), new Set(roster));
    if (relayMode) {
        await requireRelays(roster, 'before relay cutoff');
        const traffic = () => Promise.all(roster.map(id => pages.get(id).evaluate(() => phone.receivedMediaBytes())));
        const before = await traffic();
        assert(before.every(n => n > 0), 'Every participant must receive media before the outage');
        // Negative control. Stop only the namespace's disposable relay.
        // No direct fallback may carry any fresh media packets afterwards.
        const stopped = once(turn, 'exit');
        turn.kill('SIGTERM');
        await Promise.race([stopped, delay(3000)]);
        if (turn.exitCode === null && turn.signalCode === null) {
            turn.kill('SIGKILL');
            await stopped;
        }
        await speak(roster, roster);
        await delay(1800);
        const afterStop = await traffic();
        await delay(2500);
        const final = await traffic();
        assert(final.every((n, i) => n <= afterStop[i]),
            'Media still arrived after stopping the isolated relay');
        console.log('PASS relay cutoff stopped inbound media across the whole conference.');
    }
    assert(allTalking.passed, 'All simultaneous speakers must be heard');
    assert.equal(verified, allDirections, 'Every speaker must reach all nineteen listeners with decoded audio');
    assert(allCameras.passed, 'Each of the twenty active cameras must be decoded by another member');
    console.log('PASS: each of twenty members could speak and be heard by the other nineteen, with new decoded samples and energy for all 380 directions.');
    if (measurementError) throw measurementError;
    console.log('PASS browser RTP payload only, synthetic 96x64 at 5 fps, 19 audio subscriptions and one camera per client.');
    console.log('RTP_PAYLOAD ' + JSON.stringify(payload));
    console.log('Browser receive plus transmit may count media on multiple endpoints. Rates sum per-report bit/s. ' +
        'Excludes protocol headers, signalling and relay hops. No provider accounting or free allowance is inferred.');
} finally {
    await Promise.all(browsers.map(browser => browser.close()));
    website?.close();
    if (turn && turn.exitCode === null && turn.signalCode === null && turn.pid) {
        const ended = once(turn, 'exit');
        turn.kill('SIGTERM');
        await Promise.race([ended, delay(2500)]);
        if (turn.exitCode === null) turn.kill('SIGKILL');
    }
    if (sfu && sfu.exitCode === null && sfu.pid) {
        const ended = once(sfu, 'exit');
        sfu.kill('SIGTERM');
        await Promise.race([ended, delay(2500)]);
        if (sfu.exitCode === null) sfu.kill('SIGKILL');
    }
    await rm(scratch, { recursive: true, force: true });
}
