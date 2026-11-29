// Needs the testkit mock server (TESTKIT_URL, default http://localhost:8080). Run by ../test.sh.
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer as createHttpServer } from 'node:http';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, test } from 'node:test';

import { browserLogin, runCli } from './drive.mjs';

const IDP = process.env.TESTKIT_URL || 'http://localhost:8080';
const SCHEMA = JSON.parse(readFileSync(new URL('../../../specs/schemas/oauth2-token.schema.json', import.meta.url)));
const SECRET = { MOCK_SECRET: 'mock-secret' };

const work = mkdtempSync(join(tmpdir(), 'login-'));
after(() => rmSync(work, { recursive: true, force: true }));

let files = 0;
const outFile = () => join(work, `token-${++files}.json`);
const flags = (out, ...extra) => [
  '--authorization-url', `${IDP}/oauth/authorize`,
  '--token-url', `${IDP}/oauth/token`,
  '--client-id', 'mock-client',
  '--client-secret-env', 'MOCK_SECRET',
  '--out', out,
  '--timeout', '30',
  ...extra,
];

async function start(args, env = SECRET) {
  const run = runCli(args, env);
  const authUrl = await run.authUrl;
  assert.ok(authUrl, `no authorization URL: ${JSON.stringify(authUrl ? '' : await run.done)}`);
  return { ...run, authUrl: new URL(authUrl) };
}

function assertMatchesSchema(token) {
  for (const key of SCHEMA.required) assert.ok(key in token, `missing ${key}`);
  for (const [key, value] of Object.entries(token)) {
    const rule = SCHEMA.properties[key];
    assert.ok(rule, `unexpected ${key}`);
    if (rule.type === 'integer') assert.ok(Number.isInteger(value), key);
    else assert.equal(typeof value, rule.type, key);
    if (rule.pattern) assert.match(value, new RegExp(rule.pattern));
    if (rule.minLength) assert.ok(value.length >= rule.minLength, key);
  }
}

async function assertAccepted(out, sub = 'alice') {
  const token = JSON.parse(readFileSync(out));
  assertMatchesSchema(token);
  assert.equal(statSync(out).mode & 0o777, 0o600);
  const response = await fetch(`${IDP}/oauth/protected`, {
    headers: { Authorization: `Bearer ${token.accessToken}` },
  });
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { sub });
  return token;
}

test('login happy path', async () => {
  const out = outFile();
  writeFileSync(out, 'old', { mode: 0o644 });
  const run = await start(flags(out, '--scope', 'api'));
  assert.equal(run.authUrl.searchParams.get('code_challenge_method'), 'S256');
  assert.equal(run.authUrl.searchParams.get('scope'), 'api');
  const redirect = new URL(run.authUrl.searchParams.get('redirect_uri'));
  assert.equal(redirect.hostname, '127.0.0.1');
  assert.ok(Number(redirect.port) > 0);

  const callback = await browserLogin(run.authUrl);
  const page = await fetch(callback);
  const text = await page.text();
  const { code, stdout, stderr } = await run.done;
  assert.equal(code, 0, stderr);
  assert.equal(page.status, 200);

  const token = await assertAccepted(out);
  assert.ok(token.refreshToken);
  assert.equal(token.scope, 'api');
  assert.ok(token.refreshAtMs < token.expiresAtMs);
  const authorizationCode = new URL(callback).searchParams.get('code');
  for (const secret of [token.accessToken, token.refreshToken, authorizationCode, 'mock-secret', 'code_verifier']) {
    assert.ok(!`${stdout}${stderr}${text}`.includes(secret), 'output leaks a secret');
  }
  assert.deepEqual(readdirSync(work).filter((name) => name.endsWith('.tmp')), []);
});

test('post client auth, public client, params, audience and a fixed port', async () => {
  const probe = createServer();
  const port = await new Promise((resolve) => probe.listen(0, '127.0.0.1', () => resolve(probe.address().port)));
  await new Promise((resolve) => probe.close(resolve));

  const out = outFile();
  const redirectUri = `http://127.0.0.1:${port}/callback`;
  const run = await start(
    flags(out, '--client-auth', 'post', '--redirect-uri', redirectUri, '--audience', 'aud',
      '--param', 'prompt=login', '--param', 'resource=a=b'),
  );
  assert.equal(run.authUrl.searchParams.get('redirect_uri'), redirectUri);
  assert.equal(run.authUrl.searchParams.get('audience'), 'aud');
  assert.equal(run.authUrl.searchParams.get('prompt'), 'login');
  assert.equal(run.authUrl.searchParams.get('resource'), 'a=b');
  await fetch(await browserLogin(run.authUrl));
  assert.equal((await run.done).code, 0);
  await assertAccepted(out);

  const publicOut = outFile();
  const args = flags(publicOut).filter((arg) => arg !== '--client-secret-env' && arg !== 'MOCK_SECRET');
  args[args.indexOf('mock-client')] = 'mock-public';
  const second = await start(args);
  await fetch(await browserLogin(second.authUrl, 'user7', 'pw7'));
  assert.equal((await second.done).code, 0);
  await assertAccepted(publicOut, 'user7');
});

test('wrong state keeps waiting', async () => {
  const out = outFile();
  const run = await start(flags(out));
  const callback = new URL(await browserLogin(run.authUrl));
  const forged = new URL(callback);
  forged.searchParams.set('state', 'forged');
  assert.equal((await fetch(forged)).status, 400);
  forged.searchParams.delete('state');
  assert.equal((await fetch(forged)).status, 400);
  assert.equal((await fetch(new URL('/favicon.ico', callback))).status, 404);
  assert.equal((await fetch(callback, { method: 'POST' })).status, 404);
  assert.equal(run.child.exitCode, null);
  assert.ok(!existsSync(out));
  assert.equal((await fetch(callback)).status, 200);
  assert.equal((await run.done).code, 0);
});

test('timeout', async () => {
  const out = outFile();
  const args = flags(out);
  args[args.indexOf('30')] = '1';
  const { code, stderr } = await runCli(args, SECRET).done;
  assert.equal(code, 1);
  assert.match(stderr, /timed out/);
  assert.ok(!existsSync(out));
});

// A token endpoint that answers after delayMs, or never.
async function tokenEndpoint(delayMs) {
  const server = createHttpServer((request, response) => {
    request.resume();
    if (delayMs !== undefined) {
      setTimeout(() => response.end('{"access_token":"slow","token_type":"Bearer"}'), delayMs);
    }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    url: `http://127.0.0.1:${server.address().port}/token`,
    close: () => {
      server.closeAllConnections();
      server.close();
    },
  };
}

async function loginAgainst(endpoint, waitMs) {
  const out = outFile();
  const args = flags(out, '--token-url', endpoint.url);
  args[args.indexOf('30')] = '4';
  const run = await start(args);
  await new Promise((resolve) => setTimeout(resolve, waitMs));
  const response = await fetch(await browserLogin(run.authUrl));
  const result = await run.done;
  endpoint.close();
  return { out, status: response.status, ...result };
}

test('the redirect timeout stops once the redirect is accepted', async () => {
  const { out, status, code, stderr } = await loginAgainst(await tokenEndpoint(2500), 2500);
  assert.equal(code, 0, stderr);
  assert.equal(status, 200);
  assert.equal(JSON.parse(readFileSync(out)).accessToken, 'slow');
});

test('a token endpoint that never answers is given up on', { timeout: 20_000 }, async () => {
  const { out, status, code, stderr } = await loginAgainst(await tokenEndpoint(), 0);
  assert.equal(code, 1);
  assert.equal(status, 400);
  assert.match(stderr, /token request failed/);
  assert.ok(!existsSync(out));
});

test('usage errors: non-loopback, missing flag, bad values', async () => {
  const out = outFile();
  const without = (flag) => {
    const args = flags(out);
    args.splice(args.indexOf(flag), 2);
    return args;
  };
  const cases = [
    flags(out, '--redirect-uri', 'http://example.test/callback'),
    flags(out, '--redirect-uri', 'http://0.0.0.0:0/callback'),
    flags(out, '--redirect-uri', 'http://127.0.0.1@example.test/callback'),
    flags(out, '--redirect-uri', 'https://127.0.0.1:0/callback'),
    flags(out, '--redirect-uri', 'nonsense'),
    without('--authorization-url'),
    without('--token-url'),
    without('--client-id'),
    flags(out, '--token-url', 'nonsense'),
    flags(out, '--client-auth', 'jwt'),
    flags(out, '--param', 'novalue'),
    flags(out, '--timeout', 'soon'),
    flags(out, '--client-secret', 'on-argv'),
    flags(out, '--client-secret-env', 'NOT_SET_ANYWHERE'),
    flags(out, 'positional'),
  ];
  for (const args of cases) {
    const { code, stderr } = await runCli(args, SECRET).done;
    assert.equal(code, 2, `${args.join(' ')}: ${stderr}`);
    assert.match(stderr, /usage:/);
    assert.ok(!stderr.includes('on-argv') && !stderr.includes('mock-secret'));
  }
  assert.ok(!existsSync(out));
});

async function failedLogin(args, callbackOf, env) {
  const run = await start(args, env);
  const response = await fetch(await callbackOf(run.authUrl));
  assert.equal(response.status, 400);
  const result = await run.done;
  assert.equal(result.code, 1, result.stderr);
  return result.stderr;
}

test('server error', async () => {
  const out = outFile();
  const withQuery = (query) => (authUrl) =>
    `${authUrl.searchParams.get('redirect_uri')}?state=${authUrl.searchParams.get('state')}&${query}`;

  assert.match(await failedLogin(flags(out), withQuery('error=access_denied')), /error=access_denied/);
  assert.match(await failedLogin(flags(out), withQuery('error=%3Cscript%3E')), /error=unknown_error/);
  assert.match(await failedLogin(flags(out), withQuery('nothing=1')), /no code/);
  assert.match(await failedLogin(flags(out), withQuery('code=bogus')), /status=400 error=invalid_grant/);
  assert.match(
    await failedLogin(flags(out, '--scope', 'fail:invalid_scope'), browserLogin),
    /status=400 error=invalid_scope/,
  );
  const wrongSecret = await failedLogin(flags(out), browserLogin, { MOCK_SECRET: 'wrong-one' });
  assert.match(wrongSecret, /status=401 error=invalid_client/);
  assert.ok(!wrongSecret.includes('wrong-one'));
  assert.match(
    await failedLogin(flags(out, '--token-url', `${IDP}/nowhere`), browserLogin),
    /status=404/,
  );
  assert.match(
    await failedLogin(flags(out, '--token-url', 'http://127.0.0.1:1/token'), browserLogin),
    /token request failed/,
  );
  assert.ok(!existsSync(out));
});

test('cannot listen or write', async () => {
  const busy = createServer();
  const port = await new Promise((resolve) => busy.listen(0, '127.0.0.1', () => resolve(busy.address().port)));
  const listen = await runCli(flags(outFile(), '--redirect-uri', `http://127.0.0.1:${port}/callback`), SECRET).done;
  busy.close();
  assert.equal(listen.code, 1);
  assert.match(listen.stderr, /EADDRINUSE/);

  const out = join(work, 'missing-dir', 'token.json');
  assert.match(await failedLogin(flags(out), browserLogin), /cannot write .*ENOENT/);
  assert.ok(!existsSync(out));
});
