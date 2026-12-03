import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { canonical, generateIdentity, open, seal } from '../../cipher/protocol.js';

// Private identities and the shared conversation secret exist only in this disposable host process.
const [runner, adb, ...device] = process.argv.slice(2);
if (!runner || !adb) throw new Error('Pass the disposable Android instrumentation runner and its adb command.');
const source = await generateIdentity();
const recipient = await generateIdentity();
const other = await generateIdentity();
const phrase = 'Synthetic relay interop test phrase';
const message = 'Offline delivery test across three nearby links.';
const sealed = await seal(source, canonical(recipient.card), message, phrase);
const fixture = Buffer.from(sealed).toString('base64url');
const method = 'com.vellivex.messenger.MessengerRelayCustodyTest#fourIndependentEncryptedQueuesRelayAcrossThreeVerifiedSessions';
const result = execFileSync(adb, [...device, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class', method, '-e', 'disableAnalytics', 'true',
  '-e', 'messengerSyntheticRelay', fixture, runner], { encoding: 'utf8', timeout: 120_000, maxBuffer: 512 * 1024 });
assert.match(result, /^INSTRUMENTATION_CODE: -1\s*$/m);
assert.match(result, /^INSTRUMENTATION_STATUS_CODE: 0\s*$/m);
assert.doesNotMatch(result, /^INSTRUMENTATION_STATUS_CODE: -[0-9]+\s*$/m);
assert.match(result, /OK \(1 test\)/);
const encoded = result.match(/^INSTRUMENTATION_STATUS: messengerSyntheticRelayOutput=([A-Za-z0-9_-]+)\s*$/m)?.[1];
assert.ok(encoded, 'Destination did not supply its synthetic reassembled package.');
const arrived = Buffer.from(encoded, 'base64url').toString('utf8');
assert.deepEqual(JSON.parse(arrived), JSON.parse(sealed));
await assert.rejects(open(other, canonical(source.card), arrived, phrase));
assert.equal(await open(recipient, canonical(source.card), arrived, phrase), message);
console.log('Three simulated nearby hops preserved the sealed package. Only the destination test Vault opened it.');
