#!/usr/bin/env node
// Interactive OAuth2 login (authorization code + PKCE) before a k6 test.
// Writes the token to a file that the script passes to OAuth2Client.seed().
// Copyright MaxoPerf. SPDX-License-Identifier: Apache-2.0
import { createHash, randomBytes } from 'node:crypto';
import { chmodSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { parseArgs } from 'node:util';

const USAGE = `usage: node bin/login.mjs --authorization-url URL --token-url URL --client-id ID
  [--client-secret-env NAME] [--client-auth basic|post] [--scope S] [--audience A]
  [--redirect-uri http://127.0.0.1:0/callback] [--param k=v]... [--out maxoperf-oauth2-token.json]
  [--timeout 300]
`;

function exit(code, message) {
  process.stderr.write(`${message}\n`);
  process.exit(code);
}
const usage = (message) => exit(2, `${message}\n${USAGE}`);

function readOptions() {
  const string = { type: 'string' };
  let values;
  try {
    ({ values } = parseArgs({
      options: {
        'authorization-url': string,
        'token-url': string,
        'client-id': string,
        'client-secret-env': string,
        'client-auth': { ...string, default: 'basic' },
        scope: string,
        audience: string,
        'redirect-uri': { ...string, default: 'http://127.0.0.1:0/callback' },
        param: { ...string, multiple: true, default: [] },
        out: { ...string, default: 'maxoperf-oauth2-token.json' },
        timeout: { ...string, default: '300' },
      },
    }));
  } catch {
    // The parser message echoes arguments, which may be a secret typed by mistake.
    usage('unknown or incomplete argument');
  }
  for (const name of ['authorization-url', 'token-url', 'client-id']) {
    if (!values[name]) usage(`missing --${name}`);
  }
  const url = (name) => {
    try {
      const parsed = new URL(values[name]);
      if (parsed.protocol === 'http:' || parsed.protocol === 'https:') return parsed;
    } catch {
      // reported below
    }
    return usage(`--${name} is not an http(s) URL`);
  };
  if (!['basic', 'post'].includes(values['client-auth'])) usage('--client-auth must be basic or post');

  const redirect = url('redirect-uri');
  // The code must never leave this machine.
  if (
    redirect.protocol !== 'http:' ||
    !['127.0.0.1', '[::1]', 'localhost'].includes(redirect.hostname) ||
    redirect.username ||
    redirect.password ||
    redirect.hash
  ) {
    usage('--redirect-uri must be http on 127.0.0.1, [::1] or localhost');
  }

  const params = {};
  for (const pair of values.param) {
    const at = pair.indexOf('=');
    if (at < 1) usage('--param must be key=value');
    params[pair.slice(0, at)] = pair.slice(at + 1);
  }

  const timeout = Number(values.timeout);
  if (!(timeout > 0 && timeout <= 86400)) usage('--timeout must be between 1 and 86400 seconds');

  let secret;
  if (values['client-secret-env']) {
    secret = process.env[values['client-secret-env']];
    if (!secret) usage('the environment variable named by --client-secret-env is not set');
  }

  return {
    authorizationUrl: url('authorization-url'),
    tokenUrl: url('token-url').href,
    clientId: values['client-id'],
    clientAuth: values['client-auth'],
    secret,
    scope: values.scope,
    audience: values.audience,
    redirect,
    params,
    out: values.out,
    timeout,
  };
}

const options = readOptions();
const state = randomBytes(16).toString('base64url');
const codeVerifier = randomBytes(32).toString('base64url');
let redirectUri;

const safeError = (error) =>
  typeof error === 'string' && /^[A-Za-z0-9_.-]{1,64}$/.test(error) ? error : 'unknown_error';

async function exchange(code) {
  const body = new URLSearchParams(options.params);
  body.set('grant_type', 'authorization_code');
  body.set('code', code);
  body.set('redirect_uri', redirectUri);
  body.set('code_verifier', codeVerifier);
  if (options.audience) body.set('audience', options.audience);
  const headers = { Accept: 'application/json' };
  if (options.secret && options.clientAuth === 'basic') {
    const pair = `${encodeURIComponent(options.clientId)}:${encodeURIComponent(options.secret)}`;
    headers.Authorization = `Basic ${Buffer.from(pair).toString('base64')}`;
  } else {
    body.set('client_id', options.clientId);
    if (options.secret) body.set('client_secret', options.secret);
  }

  const requestedAtMs = Date.now();
  let response;
  try {
    const signal = AbortSignal.timeout(Math.ceil(Math.min(options.timeout, 30) * 1000));
    response = await fetch(options.tokenUrl, { method: 'POST', headers, body, redirect: 'manual', signal });
  } catch {
    throw new Error('token request failed');
  }
  const data = await response.json().catch(() => null);
  if (response.status !== 200 || typeof data?.access_token !== 'string' || !data.access_token) {
    throw new Error(`status=${response.status} error=${safeError(data?.error)}`);
  }

  // Same shape and refresh margin as the library: specs/schemas/oauth2-token.schema.json
  const token = {
    schemaVersion: '1.0.0',
    accessToken: data.access_token,
    tokenType: data.token_type || 'Bearer',
  };
  if (data.refresh_token) token.refreshToken = data.refresh_token;
  const expiresIn = Number(data.expires_in ?? NaN);
  if (expiresIn >= 0) {
    token.expiresAtMs = requestedAtMs + Math.round(expiresIn * 1000);
    token.refreshAtMs = token.expiresAtMs - Math.round(Math.max(10, Math.min(60, expiresIn / 10)) * 1000);
  }
  if (data.scope) token.scope = data.scope;
  if (data.id_token) token.idToken = data.id_token;
  return token;
}

// Written to a new 0600 file first, so an existing file never keeps wider permissions.
function save(token) {
  const temp = `${options.out}.${process.pid}.tmp`;
  try {
    writeFileSync(temp, `${JSON.stringify(token, null, 2)}\n`, { mode: 0o600, flag: 'wx' });
    chmodSync(temp, 0o600);
    renameSync(temp, options.out);
  } catch (error) {
    rmSync(temp, { force: true });
    throw new Error(`cannot write ${options.out}: ${error.code}`);
  }
}

function reply(response, status, text, then) {
  response.writeHead(status, {
    'Content-Type': 'text/plain; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'close',
  });
  if (then) {
    if (response.destroyed) then();
    else response.on('close', then);
  }
  response.end(`${text}\n`);
}

let handled = false;
let redirectTimer;
const server = createServer(async (request, response) => {
  let url;
  try {
    url = new URL(`http://loopback${request.url}`);
  } catch {
    return reply(response, 404, 'Not found.');
  }
  if (request.method !== 'GET' || url.pathname !== options.redirect.pathname) {
    return reply(response, 404, 'Not found.');
  }
  // A code is exchanged once, and only for the state of this login.
  if (handled || url.searchParams.get('state') !== state) {
    return reply(response, 400, 'Unexpected request. Still waiting for the login redirect.');
  }
  handled = true;
  clearTimeout(redirectTimer); // only the wait for the redirect; the token request has its own bound
  try {
    const error = url.searchParams.get('error');
    if (error !== null) throw new Error(`authorization error=${safeError(error)}`);
    const code = url.searchParams.get('code');
    if (!code) throw new Error('the redirect has no code');
    save(await exchange(code));
    reply(response, 200, 'Login complete. You can close this window.', () =>
      exit(0, `token written to ${options.out}`),
    );
  } catch (error) {
    reply(response, 400, 'Login failed. See the terminal.', () => exit(1, `login failed: ${error.message}`));
  }
});

server.on('error', (error) => exit(1, `cannot listen on the redirect URI: ${error.code}`));

const listenHost = options.redirect.hostname.replace(/^\[|\]$/g, '');
const listenPort = options.redirect.port === '' ? 80 : Number(options.redirect.port);
server.listen(listenPort, listenHost, () => {
  if (listenPort === 0) options.redirect.port = String(server.address().port);
  redirectUri = options.redirect.href;

  const url = options.authorizationUrl;
  const query = {
    ...options.params,
    response_type: 'code',
    client_id: options.clientId,
    redirect_uri: redirectUri,
    scope: options.scope,
    audience: options.audience,
    state,
    code_challenge: createHash('sha256').update(codeVerifier).digest('base64url'),
    code_challenge_method: 'S256',
  };
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined) url.searchParams.set(key, value);
  }
  process.stderr.write(`Open this URL in a browser to log in:\n${url.href}\n`);
  redirectTimer = setTimeout(() => exit(1, 'login failed: timed out waiting for the redirect'), options.timeout * 1000);
});
