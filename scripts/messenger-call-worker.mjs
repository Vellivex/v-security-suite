// Test exactly the JS literal permitted by MessengerCallFrames.kt in either
// the pinned Element Call AAR or a built Messenger APK. Never fetch code here.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';

const root = new URL('../apps/messenger/android/app/src/main/',import.meta.url);
const kotlin = readFileSync(new URL('java/com/vellivex/messenger/MessengerCallFrames.kt',root),'utf8');
const path = process.env.MESSENGER_ELEMENT_BUNDLE;
assert.ok(path, 'Set MESSENGER_ELEMENT_BUNDLE to the pinned Element Call AAR or a Messenger APK');
const bundle = execFileSync('unzip',['-p', path,'assets/element-call/assets/index-CqnG6OLe.js'],{maxBuffer:4*1024*1024});
const literal = bundle.subarray(1322242,1322242+98531);
const digest=createHash('sha256').update(literal).digest();
assert.equal(digest.toString('hex'),'f96c4bd261e8ba049afce25be926cc877b1ce4aad26eedf273367cfce5ee7439');
assert.ok(kotlin.includes(digest.toString('base64')) && kotlin.includes('1_322_242L') && kotlin.includes('ByteArray(98_531)'));
export const library = "window.VellivexFrameSource='" + literal.toString('utf8') + "';";
export const media = readFileSync(new URL('assets/messenger-call/media.js',root));
