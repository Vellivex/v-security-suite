import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import { createAppAccess, appCallScope, validateAppCallScope } from '../server/app-access/core.mjs';
import { createVerificationMailer } from '../server/app-access/mail.mjs';
import { createAppAccessGate } from '../server/app-access/gate.mjs';

const CENTRAL = 'https://call.vellivex.com';
const INTERNAL = 'https://app-access.internal';
const token = () => Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString('base64url');
const hash = async value => Buffer.from(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(value))).toString('base64url');
class D1 {
  constructor() {
    this.sql = new DatabaseSync(':memory:'); this.sql.exec(readFileSync(new URL('../server/app-access/schema.sql', import.meta.url), 'utf8'));
    this.cleanupAttempts = 0; this.cleanupClaims = 0; this.admissionAttempts = 0;
  }
  prepare(sql) {
    const db = this;
    return { sql, args: [], bind(...args) { return { ...this, args }; },
      async first() {
        if (this.sql.startsWith('INSERT INTO va_limits')) {
          if (this.sql.includes('SET expires_at=excluded.expires_at')) {
            db.cleanupClaims++;
            if (db.beforeCleanupClaim) await db.beforeCleanupClaim();
            if (db.failCleanupClaim) throw Error('fixture cleanup claim unavailable');
          } else if (++db.admissionAttempts === db.denyAdmissionAt) return null;
        }
        return db.sql.prepare(this.sql).get(...this.args) ?? null;
      },
      async all() { return { results: db.sql.prepare(this.sql).all(...this.args) }; },
      async run() { return { meta: db.sql.prepare(this.sql).run(...this.args) }; }
    };
  }
  async batch(statements) {
    const cleanup = statements[0]?.sql.startsWith('DELETE FROM va_app_sessions');
    if (cleanup) this.cleanupAttempts++;
    this.sql.exec('BEGIN');
    try {
      const result = statements.map((s, index) => {
        if (cleanup && this.failCleanup && index === 1) throw Error('fixture cleanup unavailable');
        return { results: this.sql.prepare(s.sql).all(...s.args) };
      });
      this.sql.exec('COMMIT'); return result;
    }
    catch (error) { this.sql.exec('ROLLBACK'); throw error; }
  }
  count(table) { return this.sql.prepare(`SELECT count(*) AS n FROM ${table}`).get().n; }
}
function fixture(options = {}) {
  const db = new D1(), messages = [], clock = { now: Date.now() };
  const env = { ACCOUNTS_DB: db, VELLIVEX_ACCOUNT_KEY: token(), VELLIVEX_RESEND_KEY: 're_fixture' };
  const app = createAppAccess({ now: () => clock.now, sendMail: async value => { messages.push(value); if (options.failMail) throw Error('provider private failure'); }, ...options });
  const jar = new Map();
  const call = async (path, body, extra = {}) => {
    const internal = path.startsWith('/__app_access/'), headers = { 'CF-Connecting-IP': '192.0.2.20', ...extra.headers };
    if (!internal) { headers.Origin ??= CENTRAL; headers['Sec-Fetch-Site'] ??= 'same-origin'; headers.Cookie ??= [...jar].map(([k,v]) => `${k}=${v}`).join('; '); }
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await (extra.app ?? app).fetch(new Request((internal ? INTERNAL : CENTRAL) + path, { method: body === undefined ? 'GET' : 'POST', headers, ...(body === undefined ? {} : { body: JSON.stringify(body) }) }), env);
    if (!internal && extra.updateCookies !== false) for (const value of response.headers.getSetCookie()) {
      const [name, content] = value.split(';')[0].split('='); if (content) jar.set(name, content); else jar.delete(name);
    }
    return { status: response.status, value: await response.json(), response };
  };
  const flow = async (audience = 'https://www.vellivex.com', returnPath = '/apps/vault') => {
    const state = token(), verifier = token();
    const prepare = await call('/__app_access/prepare', { audience, returnPath, state, verifierHash: await hash(verifier) });
    assert.equal(prepare.status, 200, JSON.stringify(prepare.value));
    const boot = await call('/api/app-access/bootstrap?flow=' + prepare.value.flowId);
    assert.equal(boot.status, 200, JSON.stringify(boot.value));
    return { audience, returnPath, state, verifier, ...boot.value };
  };
  const request = async (f, email = 'reader@example.test', marketingOptIn = false) => call('/api/app-access/request-code', { flowId: f.flowId, csrf: f.csrf, email, marketingOptIn });
  const verify = async (f, challengeId, code) => call('/api/app-access/verify-code', { flowId: f.flowId, csrf: f.csrf, challengeId, code });
  const redeem = async (f, redirectTo, overrides = {}) => call('/__app_access/redeem', { code: new URL(redirectTo).searchParams.get('code'), state: f.state, audience: f.audience, verifier: f.verifier, ...overrides });
  const register = async (audience, returnPath, email, optIn = false) => {
    const f = await flow(audience, returnPath), sent = await request(f, email, optIn);
    assert.equal(sent.status, 202, JSON.stringify(sent.value));
    const verified = await verify(f, sent.value.challengeId, messages.at(-1).code);
    assert.equal(verified.status, 200, JSON.stringify(verified.value));
    const redeemed = await redeem(f, verified.value.redirectTo);
    assert.equal(redeemed.status, 200, JSON.stringify(redeemed.value));
    return { f, sent, verified, redeemed };
  };
  return { db, env, app, clock, messages, jar, call, flow, request, verify, redeem, register };
}

test('verified email creates isolated identity and child session; email and code remain encrypted/MACed at rest', async () => {
  const t = fixture(), r = await t.register();
  const checked = await t.call('/__app_access/validate', { audience: r.f.audience, sessionToken: r.redeemed.value.sessionToken });
  assert.equal(checked.status, 200); assert.equal(checked.value.scope.appAccess, true);
  assert.equal(checked.value.expiresAt, t.clock.now + 30 * 86400000);
  assert.equal(t.db.count('va_users'), 1); assert.equal(t.db.count('va_sso_sessions'), 1);
  const user = t.db.sql.prepare('SELECT * FROM va_users').get(), challenge = t.db.sql.prepare('SELECT * FROM va_email_challenges').get();
  assert.equal(user.updates_opt_in, 0); assert.equal(user.updates_consent_at, null);
  assert(!user.email_cipher.includes('reader')); assert(!user.email_index.includes('@'));
  assert.match(challenge.code_mac, /^[A-Za-z0-9_-]{43}$/); assert.notEqual(challenge.code_mac, t.messages[0].code);
  assert.match(t.messages[0].code, /^\d{8}$/);
  assert(!t.db.sql.prepare("SELECT name FROM sqlite_master WHERE name LIKE 'vx_%'").get());
});

test('real edge gate and central core complete an audience-bound handoff while restoring invitation fragments only locally', async () => {
  const t = fixture(), brokerBodies = [], local = new Map(), origin = 'https://www.vellivex.com', path = '/apps/vault', fragment = '#private-local-invitation-key';
  const gate = createAppAccessGate({ now: () => t.clock.now, broker: async request => {
    brokerBodies.push(await request.clone().json()); return t.app.fetch(request, t.env);
  } });
  const jar = new Map();
  const edge = async (url, headers = {}) => {
    const clean = new URL(url, origin); clean.hash = '';
    const response = await gate.handle(new Request(clean, { headers: { 'CF-Connecting-IP': '192.0.2.20', Cookie: [...jar].map(([k,v]) => `${k}=${v}`).join('; '), ...headers } }), {});
    if (response) for (const value of response.headers.getSetCookie()) {
      const [key, content] = value.split(';')[0].split('='); if (content) jar.set(key, content); else jar.delete(key);
    }
    return response;
  };
  const renderScript = async response => {
    const html = await response.text(), matches = [...html.matchAll(/<script nonce="[^"]+">([\s\S]*?)<\/script>/g)];
    assert.equal(matches.length, 1); return matches[0][1];
  };
  let next, redacted;
  const sessionStorage = { setItem: (key,value) => local.set(key,value), getItem: key => local.get(key) ?? null, removeItem: key => local.delete(key) };
  const bootstrap = await edge(origin + path); assert.equal(bootstrap.status, 200);
  runInNewContext(await renderScript(bootstrap), { sessionStorage, location: { hash: fragment, replace: value => { next = value; } }, history: { replaceState: (_state,_title,value) => { redacted = value; } }, document: { getElementById: () => ({ textContent: '' }) } });
  assert.equal(redacted, path + '#_'); assert(!next.includes(fragment));
  const start = await edge(next, { Origin: origin, 'Sec-Fetch-Site': 'same-origin' }); assert.equal(start.status, 303);
  const authorization = new URL(start.headers.get('Location')); assert.equal(authorization.origin, CENTRAL); assert.equal(authorization.hash, '#_');
  const boot = await t.call('/api/app-access/bootstrap?flow=' + authorization.searchParams.get('flow'));
  const sent = await t.request(boot.value); assert.equal(sent.status, 202);
  const verified = await t.verify(boot.value, sent.value.challengeId, t.messages.at(-1).code); assert.equal(verified.status, 200);
  const finish = await edge(verified.value.redirectTo, { 'Sec-Fetch-Site': 'same-site' }); assert.equal(finish.status, 303);
  assert(jar.has('__Host-vellivex_app_access')); assert(![...jar.keys()].some(key => key.startsWith('__Host-vellivex_flow_')));
  assert.equal(await edge(origin + path), null);
  assert.notEqual(await edge('https://vkey.vellivex.com/'), null);
  const back = await edge(finish.headers.get('Location')); assert.equal(back.status, 200);
  runInNewContext(await renderScript(back), { sessionStorage, location: { replace: value => { next = value; } }, document: { getElementById: () => ({ textContent: '' }) } });
  assert.equal(next, path + fragment); assert.equal(local.size, 0);
  assert(!JSON.stringify(brokerBodies).includes(fragment));
  assert(!JSON.stringify(brokerBodies).includes('reader@example.test'));
  assert.equal((await edge(verified.value.redirectTo)).status, 401);
});

test('shared SSO admits a second audience without another email and logout revokes every child in that group', async () => {
  const t = fixture(), first = await t.register(), second = await t.flow('https://vkey.vellivex.com', '/');
  assert.equal(second.signedIn, true); assert.equal(second.email, 'reader@example.test');
  const next = await t.call('/api/app-access/continue', { flowId: second.flowId, csrf: second.csrf });
  assert.equal(next.status, 200); const other = await t.redeem(second, next.value.redirectTo); assert.equal(other.status, 200);
  assert.equal(t.messages.length, 1); assert.equal(t.db.count('va_app_sessions'), 2);
  const logoutFlow = await t.flow();
  assert.equal((await t.call('/api/app-access/logout', { flowId: logoutFlow.flowId, csrf: logoutFlow.csrf })).status, 200);
  for (const [audience, sessionToken] of [[first.f.audience, first.redeemed.value.sessionToken], [second.audience, other.value.sessionToken]]) {
    assert.equal((await t.call('/__app_access/validate', { audience, sessionToken })).status, 401);
  }
  assert.equal(t.db.count('va_sso_sessions'), 0); assert.equal(t.db.count('va_app_sessions'), 0);
});

test('concurrent code verification and callback redemption each succeed once', async () => {
  const t = fixture(), f = await t.flow(), sent = await t.request(f), code = t.messages[0].code;
  const verified = await Promise.all([t.verify(f, sent.value.challengeId, code), t.verify(f, sent.value.challengeId, code)]);
  assert.deepEqual(verified.map(x => x.status).sort(), [200, 401]);
  assert.equal(t.db.count('va_users'), 1); assert.equal(t.db.count('va_sso_sessions'), 1); assert.equal(t.db.count('va_handoffs'), 1);
  const redirect = verified.find(x => x.status === 200).value.redirectTo;
  const redeemed = await Promise.all([t.redeem(f, redirect), t.redeem(f, redirect)]);
  assert.deepEqual(redeemed.map(x => x.status).sort(), [200, 401]); assert.equal(t.db.count('va_app_sessions'), 1);
});

test('direct access management can sign out after app flow is consumed and cannot authorize apps', async () => {
  const t = fixture(), r = await t.register();
  const boot = await t.call('/api/app-access/bootstrap');
  assert.equal(boot.status, 200); assert.equal(boot.value.management, true);
  assert.equal(boot.value.signedIn, true); assert.equal(boot.value.email, 'reader@example.test');
  assert.match(boot.value.flowId, /^[A-Za-z0-9_-]{43}$/);
  const body = { flowId: boot.value.flowId, csrf: boot.value.csrf };
  assert.equal((await t.request(boot.value)).status, 401);
  assert.equal((await t.call('/api/app-access/continue', body)).status, 401);
  assert.equal((await t.verify(boot.value, token(), '12345678')).status, 401);
  const originalCookies = [...t.jar].map(([k,v]) => `${k}=${v}`).join('; ');
  assert.equal((await t.call('/api/app-access/logout', body)).status, 200);
  assert.equal((await t.call('/__app_access/validate', { audience: r.f.audience, sessionToken: r.redeemed.value.sessionToken })).status, 401);
  assert.equal(t.db.count('va_sso_sessions'), 0); assert.equal(t.db.count('va_logout_flows'), 0);
  assert.equal((await t.call('/api/app-access/logout', body, { headers: { Cookie: originalCookies } })).status, 401);
  const out = await t.call('/api/app-access/bootstrap'); assert.equal(out.value.signedIn, false); assert.equal(out.value.email, undefined);
});

test('management logout is bound to browser, exact SSO, expiry and same-origin bootstrap', async () => {
  const t = fixture(); await t.register();
  const boot = await t.call('/api/app-access/bootstrap'), body = { flowId: boot.value.flowId, csrf: boot.value.csrf };
  const sso = t.jar.get('__Host-vellivex_apps_sso');
  assert.equal((await t.call('/api/app-access/bootstrap', undefined, { headers: { Origin: 'https://attacker.example', 'Sec-Fetch-Site': 'cross-site' } })).status, 401);
  assert.equal((await t.call('/api/app-access/logout', body, { headers: { Cookie: `__Host-vellivex_apps_sso=${sso}; __Host-vellivex_apps_browser=${token()}` } })).status, 401);
  assert.equal((await t.call('/api/app-access/logout', body, { headers: { Cookie: `__Host-vellivex_apps_sso=${token()}; __Host-vellivex_apps_browser=${t.jar.get('__Host-vellivex_apps_browser')}` } })).status, 401);
  t.clock.now += 600001;
  assert.equal((await t.call('/api/app-access/logout', body)).status, 401);
  assert.equal(t.db.count('va_sso_sessions'), 1);
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.count('va_logout_flows'), 1);
});

test('five wrong attempts consume the challenge allowance, including concurrent attempts', async () => {
  const t = fixture(), f = await t.flow(), sent = await t.request(f), right = t.messages[0].code;
  const wrong = right === '00000000' ? '00000001' : '00000000';
  const responses = await Promise.all(Array.from({ length: 7 }, () => t.verify(f, sent.value.challengeId, wrong)));
  assert(responses.every(x => x.status === 401));
  assert.equal(t.db.sql.prepare('SELECT attempts FROM va_email_challenges').get().attempts, 5);
  assert.equal((await t.verify(f, sent.value.challengeId, right)).status, 401); assert.equal(t.db.count('va_users'), 0);
});

test('resend has a true sixty-second cooldown and supersedes the older code', async () => {
  const t = fixture(), f = await t.flow(), first = await t.request(f), code = t.messages[0].code;
  t.clock.now += 59999; assert.equal((await t.request(f)).status, 429);
  t.clock.now += 1; const next = await t.request(f); assert.equal(next.status, 202);
  assert.equal((await t.verify(f, first.value.challengeId, code)).status, 401);
  assert.equal((await t.verify(f, next.value.challengeId, t.messages[1].code)).status, 200);
});

test('expiry, cross-browser binding and wrong CSRF all fail without creating an account', async () => {
  const t = fixture(), f = await t.flow(), sent = await t.request(f), code = t.messages[0].code;
  const fields = { flowId: f.flowId, csrf: f.csrf, challengeId: sent.value.challengeId, code };
  assert.equal((await t.call('/api/app-access/verify-code', fields, { headers: { Cookie: '' } })).status, 401);
  assert.equal((await t.call('/api/app-access/verify-code', { ...fields, csrf: token() })).status, 401);
  assert.equal((await t.call('/api/app-access/verify-code', fields, { headers: { Origin: 'https://vkey.vellivex.com' } })).status, 400);
  t.clock.now += 600001; assert.equal((await t.verify(f, sent.value.challengeId, code)).status, 401);
  assert.equal(t.db.count('va_users'), 0);
});

test('handoff is bound to exact audience, state and verifier and has a sixty-second deadline', async () => {
  const t = fixture(), f = await t.flow(), sent = await t.request(f), verified = await t.verify(f, sent.value.challengeId, t.messages[0].code);
  for (const overrides of [{ audience: 'https://vkey.vellivex.com' }, { state: token() }, { verifier: token() }]) {
    assert.equal((await t.redeem(f, verified.value.redirectTo, overrides)).status, 401);
  }
  t.clock.now += 60001; assert.equal((await t.redeem(f, verified.value.redirectTo)).status, 401); assert.equal(t.db.count('va_app_sessions'), 0);
});

test('failed or ambiguous mail delivery cannot activate a challenge and never exposes provider errors', async () => {
  const t = fixture({ failMail: true }), f = await t.flow(), sent = await t.request(f);
  assert.equal(sent.status, 503); assert.equal(sent.value.error, 'email_unavailable');
  assert(!JSON.stringify(sent.value).includes('provider private'));
  const row = t.db.sql.prepare('SELECT * FROM va_email_challenges').get(); assert.equal(row.used, 1); assert.equal(row.delivery, 'failed');
  assert.equal(t.db.count('va_users'), 0);
});

test('persisted free sender budgets stop actual sends and cannot be increased through configuration', async () => {
  const t = fixture({ budgets: { daily: 1, monthly: 1 } }), f = await t.flow();
  assert.equal((await t.request(f)).status, 202);
  const second = await t.flow(); const denied = await t.request(second, 'another@example.test');
  assert.equal(denied.status, 429); assert.equal(denied.value.error, 'mail_limit'); assert.equal(t.messages.length, 1);
  assert.throws(() => createAppAccess({ budgets: { daily: 11, monthly: 300 } }), /Invalid verification mail budget/);
  assert.throws(() => createAppAccess({ budgets: { daily: 10, monthly: 301 } }), /Invalid verification mail budget/);
});

test('website mail defaults enforce both new caps using the existing D1 budget counters', async () => {
  const now = Date.UTC(2026, 0, 15, 12);
  for (const {key, cap, expiresAt} of [
    {key: 'd:2026-01-15', cap: 10, expiresAt: Date.UTC(2026, 0, 16)},
    {key: 'm:2026-01', cap: 300, expiresAt: Date.UTC(2026, 1, 1)},
  ]) {
    const t = fixture();
    t.clock.now = now;
    const count = t.db.sql.prepare('SELECT sent FROM va_mail_budget WHERE key=?');
    t.db.sql.prepare('INSERT INTO va_mail_budget(key,sent,expires_at) VALUES(?,?,?)').run(key, cap - 1, expiresAt);
    assert.equal((await t.request(await t.flow())).status, 202);
    const denied = await t.request(await t.flow(), 'another@example.test');
    assert.equal(denied.status, 429);
    assert.equal(denied.value.error, 'mail_limit');
    assert.equal(count.get(key).sent, cap);
    assert.equal(t.messages.length, 1);
  }
});

test('user epoch, disabled state and parent removal invalidate app admission and free Call scope', async () => {
  const t = fixture(), r = await t.register(CENTRAL, '/call.html');
  const request = new Request(CENTRAL + '/api/volatile', { headers: { Cookie: '__Host-vellivex_app_access=' + r.redeemed.value.sessionToken } });
  const scope = await appCallScope(request, t.env);
  assert.equal(await validateAppCallScope(t.env, scope, t.clock.now), true);
  assert.equal(await validateAppCallScope(t.env, { ...scope, appAccess: false }, t.clock.now), false);
  t.db.sql.exec('UPDATE va_users SET epoch=epoch+1'); assert.equal(await validateAppCallScope(t.env, scope, t.clock.now), false);
  t.db.sql.exec('UPDATE va_users SET epoch=epoch-1,disabled=1'); assert.equal(await validateAppCallScope(t.env, scope, t.clock.now), false);
  t.db.sql.exec('UPDATE va_users SET disabled=0; DELETE FROM va_sso_sessions'); assert.equal(await validateAppCallScope(t.env, scope, t.clock.now), false);
});

test('optional updates consent is recorded only after verification and declined access still succeeds', async () => {
  const t = fixture(), f = await t.flow(), sent = await t.request(f, 'reader@example.test', true);
  assert.equal(t.db.count('va_users'), 0);
  assert.equal((await t.verify(f, sent.value.challengeId, t.messages[0].code)).status, 200);
  const row = t.db.sql.prepare('SELECT updates_opt_in,updates_consent_at,updates_consent_version FROM va_users').get();
  assert.equal(row.updates_opt_in, 1); assert.equal(row.updates_consent_at, t.clock.now); assert.equal(row.updates_consent_version, 'va-updates-v1');
});

test('unknown hosts, public broker routes, foreign origins, extra keys and unsafe return paths fail closed', async () => {
  const t = fixture();
  const r = await t.app.fetch(new Request('https://attacker.example/access'), t.env); assert.equal(r.status, 400);
  const broker = await t.app.fetch(new Request(CENTRAL + '/__app_access/validate', { method: 'POST' }), t.env); assert.equal(broker.status, 404);
  const bad = await t.call('/__app_access/prepare', { audience: 'https://www.vellivex.com', returnPath: '//attacker.example', state: token(), verifierHash: token() }); assert.equal(bad.status, 400);
  const extra = await t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token(), email: 'reader@example.test' }); assert.equal(extra.status, 400);
  const f = await t.flow();
  const cross = await t.call('/api/app-access/bootstrap?flow=' + f.flowId, undefined, { headers: { Origin: 'https://attacker.example', 'Sec-Fetch-Site': 'cross-site' } }); assert.equal(cross.status, 401);
});

test('prepare limits are persisted and expired rows are cleaned without removing user identities', async () => {
  const t = fixture();
  for (let i = 0; i < 20; i++) assert.equal((await t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() })).status, 200);
  assert.equal((await t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() })).status, 429);
  t.clock.now += 11 * 60000;
  assert.equal((await t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() })).status, 200);
  assert.equal(t.db.count('va_flows'), 1);
});

test('every admission limit rejects before claiming or executing expiry cleanup', async () => {
  for (const path of ['/__app_access/prepare', '/api/app-access/bootstrap']) {
    for (let denied = 1; denied <= 4; denied++) {
      const t = fixture(); t.db.denyAdmissionAt = denied;
      const body = path.includes('/prepare') ? { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() } : undefined;
      assert.equal((await t.call(path, body)).status, 429, `${path} admission ${denied}`);
      assert.equal(t.db.cleanupClaims, 0); assert.equal(t.db.cleanupAttempts, 0);
      assert.equal(t.db.count('va_flows'), 0); assert.equal(t.db.count('va_logout_flows'), 0);
    }
  }
});

test('concurrent prepare and management requests share one rolling cleanup lease across Worker instances', async () => {
  const t = fixture(); t.clock.now = Math.floor(t.clock.now / 600000) * 600000 + 1000;
  const calls = Array.from({ length: 12 }, (_, index) => {
    const app = createAppAccess({ now: () => t.clock.now, sendMail: async () => { throw Error('unexpected mail'); } });
    return index % 2
      ? t.call('/api/app-access/bootstrap', undefined, { app })
      : t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() }, { app });
  });
  assert((await Promise.all(calls)).every(response => response.status === 200));
  assert.equal(t.db.cleanupAttempts, 1); assert.equal(t.db.cleanupClaims, 12);
  t.clock.now += 599999;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 1);
  t.clock.now += 1;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 2);
});

test('a request delayed across a cleanup boundary cannot recreate an older maintenance claim', async () => {
  const t = fixture(); t.clock.now = Math.floor(t.clock.now / 600000) * 600000 + 599999;
  let release, reached;
  const waiting = new Promise(resolve => { release = resolve; }), paused = new Promise(resolve => { reached = resolve; });
  t.db.beforeCleanupClaim = async () => {
    t.db.beforeCleanupClaim = null;
    reached(); await waiting;
  };
  const old = t.call('/__app_access/prepare', { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() });
  await paused;
  t.clock.now += 2;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 1);
  release(); assert.equal((await old).status, 200);
  assert.equal(t.db.cleanupAttempts, 1);
  t.clock.now += 599999;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 1);
  t.clock.now += 1;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 2);
});

test('a failed cleanup keeps its claim while valid sign-in and expiry checks remain independent', async () => {
  const t = fixture(); t.clock.now = Math.floor(t.clock.now / 600000) * 600000 + 1000;
  t.db.failCleanup = true;
  const registered = await t.register();
  assert.equal(t.db.cleanupAttempts, 1); assert.equal(t.db.count('va_users'), 1);
  assert.equal((await t.call('/api/app-access/bootstrap')).value.signedIn, true);
  assert.equal(t.db.cleanupAttempts, 1);
  assert.equal((await t.call('/__app_access/validate', { audience: registered.f.audience, sessionToken: registered.redeemed.value.sessionToken })).status, 200);

  const challengeFlow = await t.flow(), pending = await t.request(challengeFlow, 'pending@example.test'), pendingCode = t.messages.at(-1).code;
  assert.equal(pending.status, 202);
  const handoffFlow = await t.flow(), handoff = await t.call('/api/app-access/continue', { flowId: handoffFlow.flowId, csrf: handoffFlow.csrf });
  assert.equal(handoff.status, 200);
  t.clock.now += 31 * 86400000;
  const expired = await t.call('/api/app-access/bootstrap');
  assert.equal(expired.status, 200); assert.equal(expired.value.signedIn, false); assert.equal(expired.value.email, undefined);
  assert.equal(t.db.cleanupAttempts, 2);
  assert.equal(t.db.count('va_sso_sessions'), 1); assert.equal(t.db.count('va_app_sessions'), 1);
  assert.equal((await t.call('/__app_access/validate', { audience: registered.f.audience, sessionToken: registered.redeemed.value.sessionToken })).status, 401);
  assert.equal((await t.verify(challengeFlow, pending.value.challengeId, pendingCode)).status, 401);
  assert.equal((await t.redeem(handoffFlow, handoff.value.redirectTo)).status, 401);
  assert.equal((await t.call('/api/app-access/continue', { flowId: handoffFlow.flowId, csrf: handoffFlow.csrf })).status, 401);

  t.db.failCleanup = false;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 2);
  t.clock.now += 600000;
  assert.equal((await t.call('/api/app-access/bootstrap')).status, 200);
  assert.equal(t.db.cleanupAttempts, 3);
  assert.equal(t.db.count('va_sso_sessions'), 0); assert.equal(t.db.count('va_app_sessions'), 0);
  assert.equal(t.db.count('va_users'), 1);
});

test('an unavailable cleanup claim skips all purge work without bypassing normal authentication', async () => {
  for (const path of ['/__app_access/prepare', '/api/app-access/bootstrap']) {
    const t = fixture(); t.db.failCleanupClaim = true;
    const body = path.includes('/prepare') ? { audience: CENTRAL, returnPath: '/call.html', state: token(), verifierHash: token() } : undefined;
    const response = await t.call(path, body);
    assert.equal(response.status, 200);
    assert.equal(t.db.cleanupAttempts, 0);
    assert.equal(t.db.count(path.includes('/prepare') ? 'va_flows' : 'va_logout_flows'), 1);
    assert.equal(t.db.count('va_users'), 0);
    if (path.includes('/bootstrap')) assert.equal(response.value.signedIn, false);
  }
  const t = fixture(); t.db.failCleanupClaim = true;
  const registered = await t.register();
  assert.equal((await t.call('/api/app-access/bootstrap')).value.signedIn, true);
  t.clock.now += 31 * 86400000;
  assert.equal((await t.call('/api/app-access/bootstrap')).value.signedIn, false);
  assert.equal((await t.call('/__app_access/validate', { audience: registered.f.audience, sessionToken: registered.redeemed.value.sessionToken })).status, 401);
  assert.equal(t.db.cleanupAttempts, 0); assert.equal(t.db.count('va_sso_sessions'), 1);
});

test('mail transport requires a bounded successful receipt and rejects redirects, errors and stalled streams', async () => {
  const details = { email: 'reader@example.test', code: '12345678', id: token() };
  for (const response of [new Response('{}', { status: 302 }), new Response('{}', { status: 500 }), new Response('x'.repeat(2049), { headers: { 'Content-Type': 'application/json' } }), new Response('{}', { headers: { 'Content-Type': 'application/json' } })]) {
    const mail = createVerificationMailer('re_fixture', { transport: async () => response }); await assert.rejects(mail(details));
  }
  const stalled = createVerificationMailer('re_fixture', { timeoutMs: 20, transport: async () => new Response(new ReadableStream({ pull() { return new Promise(() => {}); } }), { headers: { 'Content-Type': 'application/json' } }) });
  await assert.rejects(stalled(details));
  let calls = 0;
  const valid = createVerificationMailer('re_fixture', { transport: async (url, request) => { calls++; assert.equal(url, 'https://api.resend.com/emails'); assert.equal(request.redirect, 'manual'); assert.match(request.headers['Idempotency-Key'], /^va-signin-/); return Response.json({ id: 'fixture-receipt' }); } });
  await valid(details); assert.equal(calls, 1);
});

for (const client of ['android-messenger', 'ios-messenger'])
test(client + ' authorizes a short-lived existing account in its exact embedded browser and completes the normal app flow', async () => {
  const t = fixture();
  await t.register('https://www.vellivex.com', '/apps/mail', 'reader@example.test');
  t.jar.clear(); // Fresh tools profile. Its browser has no existing sign-in or app cookie.
  const pair = await crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'}, true, ['sign','verify']);
  const pin = Buffer.from(await crypto.subtle.exportKey('spki', pair.publicKey)).toString('base64');
  const flow = await t.flow('https://www.vellivex.com', '/apps/mail');
  const seconds = Math.floor(t.clock.now/1000);
  const base = {aud:CENTRAL, iat:seconds, exp:seconds+60, email:'reader@example.test',
    sub:'@vx_'+ 'a'.repeat(32) + ':messenger.example.test', flow:flow.flowId,
    browser:await hash(t.jar.get('__Host-vellivex_apps_browser')), audience:flow.audience, path:flow.returnPath};
  async function proof(overrides = {}) {
    const header = 'VXTOOLS1.' + Buffer.from(JSON.stringify({...base,...overrides})).toString('base64url');
    const sig = await crypto.subtle.sign({name:'ECDSA',hash:'SHA-256'},pair.privateKey, new TextEncoder().encode(header));
    return header+'.'+Buffer.from(sig).toString('base64url');
  }
  const authorize = (value, extraHeaders={}) => t.app.fetch(new Request(CENTRAL+'/api/app-access/messenger-authorize', {
    method:'POST', headers:{'cf-connecting-ip':'192.0.2.1','content-type':'application/json','x-vellivex-client':client,...extraHeaders},
    body:JSON.stringify({proof:value})}), t.env);
  const signed = await proof();
  assert.equal((await authorize(signed)).status,503);
  t.env.MESSENGER_TOOLS_PUBLIC_SPKI = pin;
  assert.equal((await authorize(signed, {Origin:'https://www.vellivex.com'})).status,400);
  for (const browserHeader of [{Cookie:'fixture=1'}, {'Sec-Fetch-Site':'same-origin'}]) {
    assert.equal((await authorize(signed, browserHeader)).status,400);
  }
  for (const unsupported of ['', 'browser', 'ios-messenger, android-messenger']) {
    assert.equal((await authorize(signed, {'x-vellivex-client':unsupported})).status,400);
  }
  assert.equal((await authorize(await proof({browser:token()}))).status,401);
  assert.equal((await authorize(await proof({path:'/apps/sms'}))).status,401);
  assert.equal((await authorize(await proof({exp:seconds-1,iat:seconds-61}))).status,401);
  assert.equal((await authorize(await proof({email:'unregistered@example.test'}))).status,401);
  const concurrent = await Promise.all([authorize(signed), authorize(signed)]);
  assert.deepEqual(concurrent.map(r=>r.status).sort(), [200,401]);
  const otherClient = client === 'android-messenger' ? 'ios-messenger' : 'android-messenger';
  assert.equal((await authorize(signed, {'x-vellivex-client':otherClient})).status,401);
  assert.equal(t.db.count('va_messenger_tool_links'),1);
  assert.equal(t.db.count('va_messenger_tool_claims'),1);
  const otherBrowser = await t.call('/api/app-access/bootstrap?flow='+flow.flowId, undefined,
    {headers:{Cookie:'__Host-vellivex_apps_browser='+token()},updateCookies:false});
  assert.equal(otherBrowser.status,401);
  const access = await t.call('/api/app-access/bootstrap?flow='+flow.flowId);
  assert.equal(access.value.email,'reader@example.test');
  assert.equal(access.value.signedIn,true);
  assert.equal(t.db.count('va_sso_sessions'),2);
  await t.call('/api/app-access/bootstrap?flow='+flow.flowId);
  assert.equal(t.db.count('va_sso_sessions'),2);
  const next = await t.call('/api/app-access/continue',{flowId:flow.flowId,csrf:access.value.csrf});
  assert.equal(next.status,200);
  const entry = await t.redeem(flow,next.value.redirectTo);
  assert.equal(entry.status,200);
  const confirmed=await t.call('/__app_access/validate',{audience:flow.audience,sessionToken:entry.value.sessionToken});
  assert.equal(confirmed.value.valid,true);
  assert.equal(confirmed.value.scope.appAccess,true);
  assert.equal(t.messages.length,1); // Only the existing web account's original verification sent mail.
});
