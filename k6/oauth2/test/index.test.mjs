import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { beforeEach, test } from 'node:test';

import { clock } from './stubs/k6.mjs';
import { server } from './stubs/http.mjs';
import { OAuth2Client, OAuth2Error } from '../index.js';

const TOKEN_URL = 'https://idp.test/token';
const DEVICE_GRANT = 'urn:ietf:params:oauth:grant-type:device_code';
const reply = (status, body) => ({ status, body: typeof body === 'string' ? body : JSON.stringify(body) });
let issued = 0;
const ok = (extra = {}) => reply(200, { access_token: `at${++issued}`, token_type: 'Bearer', ...extra });

// The cache is module-wide, so every client gets its own id.
let ids = 0;
const client = (config = {}) =>
  new OAuth2Client({
    grant: 'client_credentials',
    tokenUrl: TOKEN_URL,
    clientId: `c${++ids}`,
    clientSecret: 's3cret',
    ...config,
  });

beforeEach(() => {
  server.calls.length = 0;
  clock.sleeps.length = 0;
  server.handler = () => ok({ expires_in: 3600 });
});

const fails = (fn, status, error) =>
  assert.throws(fn, (e) => {
    assert.ok(e instanceof OAuth2Error);
    assert.deepEqual([e.status, e.error], [status, error]);
    assert.equal(e.message, `oauth2 request failed: status=${status} error=${error}`);
    return true;
  });

test('request shape per grant', () => {
  const basic = (id, secret) => `Basic ${Buffer.from(`${id}:${secret}`).toString('base64')}`;

  client({ clientId: 'a b', clientSecret: 'p:w+', scope: 'api', audience: 'aud', extraParams: { resource: 'r' } }).token();
  let [call] = server.calls;
  assert.equal(call.url, TOKEN_URL);
  assert.deepEqual(call.body, { grant_type: 'client_credentials', scope: 'api', audience: 'aud', resource: 'r' });
  assert.equal(call.params.headers.Authorization, basic('a%20b', 'p%3Aw%2B'));
  assert.equal(call.params.tags.name, 'oauth2_token');
  assert.equal(call.params.redirects, 0);
  assert.equal(call.params.responseType, 'text');

  server.calls.length = 0;
  client({ clientId: 'post-id', clientAuth: 'post' }).token();
  [call] = server.calls;
  assert.deepEqual(call.body, { grant_type: 'client_credentials', client_id: 'post-id', client_secret: 's3cret' });
  assert.equal(call.params.headers.Authorization, undefined);

  server.calls.length = 0;
  client({ clientId: 'public-id', clientSecret: undefined, grant: 'password', username: 'u', password: 'p' }).token();
  [call] = server.calls;
  assert.deepEqual(call.body, { grant_type: 'password', username: 'u', password: 'p', client_id: 'public-id' });
  assert.equal(call.params.headers.Authorization, undefined);

  server.calls.length = 0;
  client({ grant: 'refresh_token', refreshToken: 'seed-rt', scope: 'api' }).token();
  assert.deepEqual(server.calls[0].body, { grant_type: 'refresh_token', refresh_token: 'seed-rt', scope: 'api' });

  // extraParams never override protocol parameters
  server.calls.length = 0;
  client({ extraParams: { grant_type: 'nope' } }).token();
  assert.equal(server.calls[0].body.grant_type, 'client_credentials');
});

test('token shape and header', () => {
  server.handler = () => ok({ expires_in: 300, refresh_token: 'r1', scope: 's', id_token: 'idt' });
  const auth = client({ grant: 'password', username: 'u', password: 'p' });
  const token = auth.token();
  assert.deepEqual(token, {
    accessToken: `at${issued}`,
    tokenType: 'Bearer',
    refreshToken: 'r1',
    expiresAtMs: clock.now + 300_000,
    refreshAtMs: clock.now + 270_000,
    scope: 's',
    idToken: 'idt',
  });
  assert.deepEqual(auth.header(), { Authorization: `Bearer at${issued}` });
});

test('cache and refresh window', () => {
  for (const [expiresIn, margin] of [[20, 10], [300, 30], [3600, 60], ['3600', 60]]) {
    server.calls.length = 0;
    server.handler = () => ok({ expires_in: expiresIn });
    const auth = client();
    const first = auth.token();
    clock.now += (expiresIn - margin) * 1000 - 1;
    assert.equal(auth.token().accessToken, first.accessToken, `cached before margin ${expiresIn}`);
    assert.equal(server.calls.length, 1);
    clock.now += 1;
    assert.notEqual(auth.token().accessToken, first.accessToken, `refreshed at margin ${expiresIn}`);
    assert.equal(server.calls.length, 2);
  }

  // 10 s or less: fetched on every use
  server.calls.length = 0;
  server.handler = () => ok({ expires_in: 10 });
  const short = client();
  short.token();
  short.token();
  assert.equal(server.calls.length, 2);

  // no expires_in: never proactively
  server.calls.length = 0;
  server.handler = () => ok();
  const forever = client();
  const token = forever.token();
  assert.equal(token.expiresAtMs, undefined);
  clock.now += 10 ** 9;
  assert.equal(forever.token().accessToken, token.accessToken);
  assert.equal(server.calls.length, 1);
});

test('cache is shared by identical clients and separated by key', () => {
  const base = { clientId: 'shared', scope: 'a', extraParams: { x: '1', y: '2' } };
  const token = client(base).token();
  assert.equal(client({ ...base, extraParams: { y: '2', x: '1' } }).token().accessToken, token.accessToken);
  assert.equal(server.calls.length, 1);

  const variants = [
    { scope: 'b' },
    { audience: 'aud' },
    { clientAuth: 'post' },
    { clientSecret: 'other' },
    { extraParams: { x: '2' } },
    { tokenUrl: 'https://other.test/token' },
    { grant: 'password', username: 'u', password: 'p' },
    { grant: 'password', username: 'v', password: 'p' },
  ];
  for (const variant of variants) client({ ...base, ...variant }).token();
  assert.equal(server.calls.length, 1 + variants.length);
});

test('key includes password and refresh token', () => {
  for (const [grant, name, extra] of [
    ['refresh_token', 'refreshToken', {}],
    ['password', 'password', { username: 'u' }],
  ]) {
    server.calls.length = 0;
    const config = { grant, clientId: `same-${grant}`, ...extra };
    const a = client({ ...config, [name]: 'one' }).token();
    const b = client({ ...config, [name]: 'two' }).token();
    assert.equal(server.calls.length, 2);
    assert.notEqual(a.accessToken, b.accessToken);
  }
  // the key holds digests, never the raw secrets
  const key = client({ grant: 'password', username: 'u', password: 'raw-pw', clientSecret: 'raw-secret' })._key;
  assert.ok(!key.includes('raw-'));
  assert.ok(key.includes(createHash('sha256').update('raw-pw').digest('hex')));
});

test('refresh fallback', () => {
  // uses the refresh token and keeps it when the response has none
  let first = true;
  server.handler = () => {
    const extra = first ? { refresh_token: 'r1' } : {};
    first = false;
    return ok({ expires_in: 20, ...extra });
  };
  const auth = client({ grant: 'password', username: 'u', password: 'p' });
  auth.token();
  for (let i = 0; i < 2; i++) {
    clock.now += 15_000;
    assert.equal(auth.token().refreshToken, 'r1');
    assert.equal(server.calls.at(-1).body.refresh_token, 'r1');
    assert.equal(server.calls.at(-1).body.grant_type, 'refresh_token');
  }

  // configured refresh token is kept when the server does not rotate
  server.handler = () => ok({ expires_in: 20 });
  assert.equal(client({ grant: 'refresh_token', refreshToken: 'cfg' }).token().refreshToken, 'cfg');

  // rotation is followed
  server.handler = (url, body) => ok({ expires_in: 20, refresh_token: `${body.refresh_token}+` });
  const rotating = client({ grant: 'refresh_token', refreshToken: 'cfg' });
  rotating.token();
  clock.now += 15_000;
  assert.equal(rotating.token().refreshToken, 'cfg++');

  // no refresh token: the grant runs again
  server.calls.length = 0;
  server.handler = () => ok({ expires_in: 20 });
  const cc = client();
  cc.token();
  clock.now += 15_000;
  cc.token();
  assert.equal(server.calls[1].body.grant_type, 'client_credentials');

  // invalid_grant on refresh re-grants once for password and client_credentials
  for (const config of [{ grant: 'password', username: 'u', password: 'p' }, {}]) {
    server.handler = (url, body) =>
      body.grant_type === 'refresh_token' ? reply(400, { error: 'invalid_grant' }) : ok({ expires_in: 20, refresh_token: 'r' });
    const c = client(config);
    c.token();
    server.calls.length = 0;
    clock.now += 15_000;
    c.token();
    assert.deepEqual(server.calls.map((x) => x.body.grant_type), ['refresh_token', config.grant ?? 'client_credentials']);
  }

  // not for refresh_token, and not for other errors
  server.handler = () => reply(400, { error: 'invalid_grant' });
  server.calls.length = 0;
  fails(() => client({ grant: 'refresh_token', refreshToken: 'x' }).token(), 400, 'invalid_grant');
  assert.equal(server.calls.length, 1);

  server.handler = () => ok({ expires_in: 20, refresh_token: 'r' });
  const other = client();
  other.token();
  server.handler = () => reply(500, 'boom');
  server.calls.length = 0;
  clock.now += 20_000; // expired
  fails(() => other.token(), 500, 'unknown_error');
  assert.equal(server.calls.length, 1);
});

test('negative cache', () => {
  server.handler = () => reply(401, { error: 'invalid_client' });
  const auth = client();
  fails(() => auth.token(), 401, 'invalid_client');
  clock.now += 4_999;
  fails(() => auth.token(), 401, 'invalid_client');
  assert.equal(server.calls.length, 1);
  clock.now += 1;
  fails(() => auth.token(), 401, 'invalid_client');
  assert.equal(server.calls.length, 2);
  clock.now += 5_000;
  server.handler = () => ok();
  assert.ok(auth.token().accessToken);

  // transport failures (k6 option throw: true) are reported and cached too
  server.calls.length = 0;
  server.handler = () => {
    throw new Error('dial tcp: s3cret');
  };
  const down = client();
  fails(() => down.token(), 0, 'request_failed');
  fails(() => down.token(), 0, 'request_failed');
  assert.equal(server.calls.length, 1);

  server.handler = () => reply(200, { token_type: 'Bearer' });
  fails(() => client().token(), 200, 'invalid_response');
  server.handler = () => reply(200, 'not json');
  fails(() => client().token(), 200, 'unknown_error');
  // k6 reports a network failure as status 0, without throwing
  server.handler = () => ({ status: 0, body: null });
  fails(() => client().token(), 0, 'request_failed');
});

test('a failed proactive refresh keeps the token until it expires', () => {
  for (const [config, status, body] of [
    [{}, 500, 'boom'],
    [{ grant: 'password', username: 'u', password: 'p' }, 400, { error: 'invalid_grant' }],
    [{ grant: 'refresh_token', refreshToken: 'r' }, 400, { error: 'invalid_grant' }],
  ]) {
    server.handler = () => ok({ expires_in: 100, refresh_token: 'r' });
    const auth = client(config);
    const first = auth.token().accessToken;
    server.handler = () => reply(status, body);
    server.calls.length = 0;
    clock.now += 91_000; // inside the refresh margin
    assert.equal(auth.token().accessToken, first);
    const attempts = server.calls.length;
    assert.ok(attempts > 0);
    clock.now += 4_000; // the failure is still remembered
    assert.equal(auth.token().accessToken, first);
    assert.equal(server.calls.length, attempts);
    clock.now += 4_999;
    assert.equal(auth.token().accessToken, first);
    clock.now += 1; // expired, with the last failure still remembered
    fails(() => auth.token(), status, body.error ?? 'unknown_error');
  }
});

test('seed precedence', () => {
  const auth = client({ grant: 'authorization_code' });
  const token = (accessToken, expiresIn) => ({
    accessToken,
    tokenType: 'Bearer',
    ...(expiresIn && { expiresAtMs: clock.now + expiresIn * 1000, refreshAtMs: clock.now + (expiresIn - 60) * 1000 }),
  });
  auth.seed({ ...token('later', 7200), schemaVersion: '1.9.0', unknown: true });
  auth.seed(token('older', 600));
  assert.equal(auth.token().accessToken, 'later');
  assert.equal(auth.token().unknown, undefined);
  auth.seed(token('latest', 9000));
  assert.equal(auth.token().accessToken, 'latest');

  // a token without expiry is never replaced by one that expires
  const other = client({ grant: 'authorization_code' });
  other.seed({ accessToken: 'forever' });
  other.seed(token('short', 600));
  assert.deepEqual(other.token(), { accessToken: 'forever', tokenType: 'Bearer' });
  assert.equal(server.calls.length, 0);

  // a hand-written token with only expiresAtMs still refreshes before it expires
  const manual = client({ grant: 'authorization_code' });
  manual.seed({ accessToken: 'm', expiresAtMs: clock.now + 100_000, refreshToken: 'r' });
  clock.now += 90_000;
  assert.notEqual(manual.token().accessToken, 'm');

  for (const bad of [undefined, {}, { accessToken: 5 }, { accessToken: 'x', schemaVersion: '2.0.0' }]) {
    assert.throws(() => client().seed(bad), /seed:/);
  }
});

test('seeding on every iteration keeps the negative cache', () => {
  const auth = client({ grant: 'authorization_code' });
  const seed = { accessToken: 'old', refreshToken: 'r', expiresAtMs: clock.now - 1 };
  server.handler = () => reply(400, { error: 'invalid_grant' });
  for (let i = 0; i < 3; i++) {
    auth.seed(seed);
    fails(() => auth.token(), 400, 'invalid_grant');
  }
  assert.equal(server.calls.length, 1);
});

const pkce = (config) =>
  client({
    grant: 'authorization_code',
    authorizationUrl: 'https://idp.test/authorize',
    redirectUri: 'https://example.test/callback',
    ...config,
  });

test('pkce', () => {
  const auth = pkce({ clientId: 'web app', scope: 'a b', audience: 'aud', extraParams: { prompt: 'login', state: 'fixed' } });
  const request = auth.authorizationRequest();
  const url = new URL(request.url);
  assert.equal(url.origin + url.pathname, 'https://idp.test/authorize');
  assert.deepEqual(Object.fromEntries(url.searchParams), {
    response_type: 'code',
    client_id: 'web app',
    redirect_uri: 'https://example.test/callback',
    scope: 'a b',
    audience: 'aud',
    prompt: 'login',
    state: request.state,
    code_challenge: createHash('sha256').update(request.codeVerifier).digest('base64url'),
    code_challenge_method: 'S256',
  });
  assert.match(request.codeVerifier, /^[A-Za-z0-9_-]{43}$/);
  assert.match(request.state, /^[A-Za-z0-9_-]{22}$/);
  assert.notEqual(auth.authorizationRequest().state, request.state);
  assert.ok(pkce({ authorizationUrl: 'https://idp.test/a?tenant=1' }).authorizationRequest().url.includes('?tenant=1&'));

  server.handler = () => ok({ expires_in: 3600, refresh_token: 'r' });
  const redirect = `https://example.test/callback?state=${request.state}&code=a+b%2Bc#frag`;
  const token = auth.exchangeRedirect(request, redirect);
  assert.equal(server.calls.length, 1);
  assert.deepEqual(server.calls[0].body, {
    grant_type: 'authorization_code',
    code: 'a b+c',
    redirect_uri: 'https://example.test/callback',
    code_verifier: request.codeVerifier,
    audience: 'aud',
    prompt: 'login',
    state: 'fixed',
  });
  assert.equal(auth.token().accessToken, token.accessToken);
});

test('pkce rejects a bad redirect without a token request', () => {
  const auth = pkce();
  const request = auth.authorizationRequest();
  const base = 'https://example.test/callback';
  fails(() => auth.exchangeRedirect(request, `${base}?state=other&code=c`), 0, 'state_mismatch');
  fails(() => auth.exchangeRedirect(request, `${base}?code=c`), 0, 'state_mismatch');
  fails(() => auth.exchangeRedirect(request, `${base}?state=${request.state}&error=access_denied`), 0, 'access_denied');
  fails(() => auth.exchangeRedirect(request, `${base}?state=${request.state}&error=%3Cb%3E`), 0, 'unknown_error');
  fails(() => auth.exchangeRedirect(request, `${base}?state=${request.state}`), 0, 'invalid_redirect');
  fails(() => auth.exchangeRedirect(request, `${base}?state=%zz`), 0, 'invalid_redirect');
  fails(() => auth.exchangeRedirect(request, undefined), 0, 'invalid_redirect');
  assert.equal(server.calls.length, 0);

  assert.throws(() => client({ grant: 'authorization_code' }).authorizationRequest(), /authorizationUrl/);
  assert.throws(() => pkce({ redirectUri: undefined }).authorizationRequest(), /redirectUri/);
});

test('login_required', () => {
  for (const config of [{ grant: 'authorization_code' }, { grant: 'device_code', deviceAuthorizationUrl: 'https://idp.test/d' }]) {
    const auth = client(config);
    fails(() => auth.token(), 0, 'login_required');
    // an unexpired token without refresh token stays usable inside the refresh window
    auth.seed({ accessToken: 'a', expiresAtMs: clock.now + 5_000, refreshAtMs: clock.now - 1 });
    assert.equal(auth.token().accessToken, 'a');
    clock.now += 5_000;
    fails(() => auth.token(), 0, 'login_required');
  }
  assert.equal(server.calls.length, 0);
});

const deviceClient = (config) =>
  client({ grant: 'device_code', deviceAuthorizationUrl: 'https://idp.test/device', ...config });

function deviceServer(authorization, answers) {
  server.handler = (url) => {
    if (url === 'https://idp.test/device') {
      return reply(200, { device_code: 'dc', user_code: 'ABCD', verification_uri: 'https://idp.test/v', ...authorization });
    }
    const error = answers.shift();
    return error ? reply(400, { error }) : ok({ expires_in: 3600, refresh_token: 'r' });
  };
}

test('device', () => {
  deviceServer({ expires_in: 600, interval: 2, verification_uri_complete: 'https://idp.test/v?c=ABCD' }, [
    'authorization_pending',
    'slow_down',
    'authorization_pending',
  ]);
  const auth = deviceClient({ scope: 'api' });
  let prompt;
  const token = auth.deviceLogin({ onPrompt: (p) => (prompt = p) });
  assert.deepEqual(prompt, {
    verificationUri: 'https://idp.test/v',
    verificationUriComplete: 'https://idp.test/v?c=ABCD',
    userCode: 'ABCD',
    expiresIn: 600,
  });
  assert.deepEqual(clock.sleeps, [2, 2, 7, 7]);
  assert.equal(auth.token().accessToken, token.accessToken);
  const [start, ...polls] = server.calls;
  assert.deepEqual(start.body, { client_id: auth._config.clientId, scope: 'api' });
  assert.equal(start.params.tags.name, 'oauth2_device');
  assert.equal(start.params.responseCallback, undefined);
  assert.equal(polls.length, 4);
  for (const poll of polls) {
    assert.deepEqual(poll.body, { grant_type: DEVICE_GRANT, device_code: 'dc' });
    assert.equal(poll.params.tags.name, 'oauth2_token');
    assert.deepEqual(poll.params.responseCallback, { statuses: [200, 400] });
  }
});

test('device expiry, denial, default prompt and bad responses', (t) => {
  const log = t.mock.method(console, 'log', () => {});
  deviceServer({ expires_in: 12 }, Array(10).fill('authorization_pending'));
  fails(() => deviceClient().deviceLogin(), 0, 'expired_token');
  assert.deepEqual(clock.sleeps, [5, 5]);
  assert.match(log.mock.calls[0].arguments[0], /https:\/\/idp\.test\/v .*ABCD/);

  deviceServer({ expires_in: 60 }, ['access_denied']);
  fails(() => deviceClient().deviceLogin(), 400, 'access_denied');

  server.handler = () => reply(200, { user_code: 'X' });
  fails(() => deviceClient().deviceLogin(), 200, 'invalid_response');
  assert.throws(() => client().deviceLogin(), /deviceAuthorizationUrl/);
});

test('device keeps polling through network and server errors until the deadline', () => {
  const answers = [() => ({ status: 0, body: null }), () => reply(503, 'down'), () => {
    throw new Error('dial');
  }, () => reply(400, { error: 'authorization_pending' }), () => reply(502, {}), () => ok()];
  server.handler = (url) =>
    url === 'https://idp.test/device'
      ? reply(200, { device_code: 'dc', user_code: 'U', verification_uri: 'v', expires_in: 600, interval: 5 })
      : answers.shift()();
  assert.ok(deviceClient().deviceLogin({ onPrompt: () => {} }).accessToken);
  // doubled after each failure, at most 30 s; back to the server's interval after an answer
  assert.deepEqual(clock.sleeps, [5, 10, 20, 30, 5, 10]);

  clock.sleeps.length = 0;
  const started = clock.now;
  server.handler = (url) =>
    url === 'https://idp.test/device'
      ? reply(200, { device_code: 'dc', user_code: 'U', verification_uri: 'v', expires_in: 100, interval: 5 })
      : reply(500, 'down');
  fails(() => deviceClient().deviceLogin({ onPrompt: () => {} }), 0, 'expired_token');
  // no wait goes past the deadline
  assert.deepEqual(clock.sleeps, [5, 10, 20, 30, 30]);
  assert.ok(clock.now - started < 100_000);
});

test('device keeps polling when rate limited', () => {
  const answers = [() => reply(429, { error: 'rate_limited' }), () => ok()];
  server.handler = (url) =>
    url === 'https://idp.test/device'
      ? reply(200, { device_code: 'dc', user_code: 'U', verification_uri: 'v', expires_in: 600, interval: 5 })
      : answers.shift()();
  clock.sleeps.length = 0;
  assert.ok(deviceClient().deviceLogin({ onPrompt: () => {} }).accessToken);
  assert.deepEqual(clock.sleeps, [5, 10]);
});

test('errors do not leak', () => {
  const sentinel = 'SENTINEL value';
  server.handler = () => reply(400, { error: `bad ${sentinel}`, error_description: sentinel });
  const auth = client({ grant: 'password', username: 'u', password: sentinel, clientSecret: sentinel });
  assert.throws(
    () => auth.token(),
    (e) => {
      assert.equal(e.error, 'unknown_error');
      const everything = `${e.message} ${e.stack} ${JSON.stringify(e)} ${Object.values(e)}`;
      assert.ok(!everything.includes('SENTINEL'));
      return true;
    },
  );
  server.handler = () => reply(400, { error: 'x'.repeat(65) });
  fails(() => client().token(), 400, 'unknown_error');
  server.handler = () => reply(400, { error: { nested: sentinel } });
  fails(() => client().token(), 400, 'unknown_error');
});

test('bad config', () => {
  const base = { grant: 'client_credentials', tokenUrl: TOKEN_URL, clientId: 'x' };
  const bad = [
    [{ grant: undefined }, 'grant'],
    [{ grant: 'implicit' }, 'grant'],
    [{ tokenUrl: undefined }, 'tokenUrl'],
    [{ clientId: '' }, 'clientId'],
    [{ clientAuth: 'jwt' }, 'clientAuth'],
    [{ grant: 'password', password: 'p' }, 'username'],
    [{ grant: 'password', username: 'u' }, 'password'],
    [{ grant: 'refresh_token' }, 'refreshToken'],
    [{ grant: 'device_code' }, 'deviceAuthorizationUrl'],
    [{ clientSecrt: 'typo' }, 'clientSecrt'],
  ];
  for (const [config, key] of bad) {
    assert.throws(() => new OAuth2Client({ ...base, ...config }), new RegExp(`\\b${key}\\b`), key);
  }
  assert.throws(() => new OAuth2Client(), /grant/);
});
