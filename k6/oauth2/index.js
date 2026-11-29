/*
 * maxoperf-k6-oauth2 0.1.0 - OAuth2 tokens for k6 scripts.
 * Copyright MaxoPerf. SPDX-License-Identifier: Apache-2.0
 * https://github.com/MaxoPerf/load-testing-plugins/tree/main/k6/oauth2
 */
import { sleep } from 'k6';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import http from 'k6/http';

const DEVICE_GRANT = 'urn:ietf:params:oauth:grant-type:device_code';
const REQUIRED = {
  client_credentials: [],
  password: ['username', 'password'],
  refresh_token: ['refreshToken'],
  authorization_code: [],
  device_code: ['deviceAuthorizationUrl'],
};
const OPTIONS = [
  'grant', 'tokenUrl', 'authorizationUrl', 'deviceAuthorizationUrl', 'clientId', 'clientSecret', 'clientAuth',
  'scope', 'audience', 'username', 'password', 'refreshToken', 'redirectUri', 'extraParams',
];
const FAILURE_TTL_MS = 5000;

// One per virtual user: k6 gives every VU its own module instance.
const cache = new Map();

export class OAuth2Error extends Error {
  constructor(status, error) {
    super(`oauth2 request failed: status=${status} error=${error}`);
    this.name = 'OAuth2Error';
    this.status = status;
    this.error = error;
  }
}

// A server's `error` field can echo input, so only short code-like values are kept.
const safeError = (error) =>
  typeof error === 'string' && /^[A-Za-z0-9_.-]{1,64}$/.test(error) ? error : 'unknown_error';

const defined = (object) => {
  const out = {};
  for (const [key, value] of Object.entries(object)) {
    if (value !== undefined && value !== '') out[key] = value;
  }
  return out;
};

const formQuery = (params) =>
  Object.entries(params)
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(value)}`)
    .join('&');

function parseQuery(url) {
  const out = {};
  const query = String(url).split('#')[0].split('?').slice(1).join('?');
  for (const pair of query.split('&')) {
    const [key, ...rest] = pair.replace(/\+/g, ' ').split('=');
    out[decodeURIComponent(key)] = decodeURIComponent(rest.join('='));
  }
  return out;
}

const randomString = (size) => encoding.b64encode(crypto.randomBytes(size), 'rawurl');
const digest = (value) => crypto.sha256(value || '', 'hex');

function toToken(data, requestedAtMs) {
  if (typeof data.access_token !== 'string' || !data.access_token) throw new OAuth2Error(200, 'invalid_response');
  const token = { accessToken: data.access_token, tokenType: data.token_type || 'Bearer' };
  if (data.refresh_token) token.refreshToken = data.refresh_token;
  const expiresIn = Number(data.expires_in);
  if (data.expires_in !== undefined && data.expires_in !== null && expiresIn >= 0) {
    token.expiresAtMs = requestedAtMs + Math.round(expiresIn * 1000);
    token.refreshAtMs = token.expiresAtMs - Math.round(Math.max(10, Math.min(60, expiresIn / 10)) * 1000);
  }
  if (data.scope) token.scope = data.scope;
  if (data.id_token) token.idToken = data.id_token;
  return token;
}

export class OAuth2Client {
  constructor(config = {}) {
    for (const key of Object.keys(config)) {
      if (!OPTIONS.includes(key)) throw new Error(`OAuth2Client: unknown option ${key}`);
    }
    if (!Object.prototype.hasOwnProperty.call(REQUIRED, config.grant)) {
      throw new Error(`OAuth2Client: grant must be one of ${Object.keys(REQUIRED).join(', ')}`);
    }
    this._config = { clientAuth: 'basic', ...config, extraParams: { ...config.extraParams } };
    for (const key of ['tokenUrl', 'clientId', ...REQUIRED[config.grant]]) this._require(key);
    const c = this._config;
    if (c.clientAuth !== 'basic' && c.clientAuth !== 'post') {
      throw new Error('OAuth2Client: clientAuth must be basic or post');
    }
    // Digests only: secrets never become part of the key.
    this._key = JSON.stringify([
      c.tokenUrl, c.grant, c.clientId, c.clientAuth, c.scope || '', c.audience || '', c.username || '',
      Object.keys(c.extraParams).sort().map((name) => [name, c.extraParams[name]]),
      digest(c.clientSecret), digest(c.password), digest(c.refreshToken),
    ]);
  }

  /**
   * Returns the cached token, refreshing it or running the grant again when needed. A refresh that
   * fails while the token has not expired yet keeps returning that token.
   */
  token() {
    const entry = this._entry();
    const cached = entry.token;
    const now = Date.now();
    // No refreshAtMs (no expires_in): `now >= undefined` is false, so never refreshed.
    if (cached && !(now >= cached.refreshAtMs)) return cached;

    const { grant, refreshToken } = this._config;
    const current = (cached && cached.refreshToken) || (grant === 'refresh_token' ? refreshToken : undefined);
    const canRegrant = grant === 'client_credentials' || grant === 'password';
    // Asked again after a request, which may have taken the token past its expiry.
    const unexpired = () => cached !== undefined && !(Date.now() >= cached.expiresAtMs);
    if (!current && !canRegrant) {
      if (unexpired()) return cached; // nothing to renew with, still valid
      throw new OAuth2Error(0, 'login_required');
    }
    if (entry.failure && now < entry.failure.untilMs) {
      if (unexpired()) return cached;
      throw entry.failure.error;
    }

    try {
      if (current) {
        try {
          return this._refresh(current);
        } catch (error) {
          if (!canRegrant || error.error !== 'invalid_grant') throw error;
        }
      }
      return this._grant(
        grant === 'password'
          ? { grant_type: grant, username: this._config.username, password: this._config.password, scope: this._config.scope }
          : { grant_type: grant, scope: this._config.scope },
      );
    } catch (error) {
      entry.failure = { error, untilMs: Date.now() + FAILURE_TTL_MS };
      if (unexpired()) return cached;
      throw error;
    }
  }

  header() {
    return { Authorization: `Bearer ${this.token().accessToken}` };
  }

  /** Puts a token (from setup() or the login CLI) into this VU's cache. */
  seed(token) {
    if (!token || typeof token.accessToken !== 'string' || !token.accessToken) {
      throw new Error('seed: token.accessToken is required');
    }
    if (token.schemaVersion !== undefined && !/^1\./.test(token.schemaVersion)) {
      throw new Error('seed: unsupported token schemaVersion');
    }
    const entry = this._entry();
    const expiry = (t) => (t.expiresAtMs === undefined ? Infinity : t.expiresAtMs);
    if (entry.token && expiry(entry.token) > expiry(token)) return;

    const copy = { accessToken: token.accessToken, tokenType: token.tokenType || 'Bearer' };
    for (const key of ['refreshToken', 'expiresAtMs', 'refreshAtMs', 'scope', 'idToken']) {
      if (token[key] !== undefined) copy[key] = token[key];
    }
    if (copy.expiresAtMs !== undefined && copy.refreshAtMs === undefined) copy.refreshAtMs = copy.expiresAtMs - 10000;
    // The remembered failure stays: re-seeding the same stale token must not retry at once.
    entry.token = copy;
  }

  /** Scripted PKCE, step 1: the URL to open, plus the state and verifier to pass to exchangeRedirect. */
  authorizationRequest() {
    this._require('authorizationUrl');
    this._require('redirectUri');
    const c = this._config;
    const state = randomString(16);
    const codeVerifier = randomString(32);
    const query = formQuery(
      defined({
        ...c.extraParams,
        response_type: 'code',
        client_id: c.clientId,
        redirect_uri: c.redirectUri,
        scope: c.scope,
        audience: c.audience,
        state,
        code_challenge: crypto.sha256(codeVerifier, 'base64rawurl'),
        code_challenge_method: 'S256',
      }),
    );
    const separator = c.authorizationUrl.includes('?') ? '&' : '?';
    return { url: `${c.authorizationUrl}${separator}${query}`, state, codeVerifier };
  }

  /** Scripted PKCE, step 2: checks the state in the redirect URL and exchanges the code. */
  exchangeRedirect(request, redirectUrl) {
    let params;
    try {
      if (typeof redirectUrl !== 'string') throw new Error('no redirect');
      params = parseQuery(redirectUrl);
    } catch (_) {
      throw new OAuth2Error(0, 'invalid_redirect');
    }
    if (!request.state || params.state !== request.state) throw new OAuth2Error(0, 'state_mismatch');
    if (params.error !== undefined) throw new OAuth2Error(0, safeError(params.error));
    if (!params.code) throw new OAuth2Error(0, 'invalid_redirect');
    return this._grant({
      grant_type: 'authorization_code',
      code: params.code,
      redirect_uri: this._config.redirectUri,
      code_verifier: request.codeVerifier,
    });
  }

  /** Device authorization flow: prompts the user, then polls until approval or expiry. */
  deviceLogin({ onPrompt } = {}) {
    this._require('deviceAuthorizationUrl');
    const c = this._config;
    // client_id is always sent (RFC 8628): k6 would send an empty form chunked, which servers reject.
    const data = this._post(
      c.deviceAuthorizationUrl,
      { client_id: c.clientId, scope: c.scope, audience: c.audience },
      'oauth2_device',
    );
    if (!data.device_code || !data.user_code || !data.verification_uri) {
      throw new OAuth2Error(200, 'invalid_response');
    }
    const prompt = {
      verificationUri: data.verification_uri,
      verificationUriComplete: data.verification_uri_complete,
      userCode: data.user_code,
      expiresIn: Number(data.expires_in) || 600,
    };
    if (onPrompt) onPrompt(prompt);
    else console.log(`To log in, open ${prompt.verificationUri} and enter the code ${prompt.userCode}`);

    const deadline = Date.now() + prompt.expiresIn * 1000;
    let interval = Number(data.interval) || 5;
    let wait = interval;
    for (;;) {
      if (Date.now() + wait * 1000 >= deadline) throw new OAuth2Error(0, 'expired_token');
      sleep(wait);
      try {
        // 400 means "still waiting": do not count those polls as failed requests.
        return this._grant(
          { grant_type: DEVICE_GRANT, device_code: data.device_code },
          { responseCallback: http.expectedStatuses(200, 400) },
        );
      } catch (error) {
        if (error.status === 0 || error.status === 429 || error.status >= 500) {
          // The user may be approving right now: back off, do not give up.
          wait = Math.min(wait * 2, Math.max(interval, 30));
          continue;
        }
        if (error.error === 'slow_down') interval += 5;
        else if (error.error !== 'authorization_pending') throw error;
        wait = interval;
      }
    }
  }

  _require(key) {
    if (!this._config[key]) throw new Error(`OAuth2Client: missing option ${key}`);
  }

  _entry() {
    if (!cache.has(this._key)) cache.set(this._key, {});
    return cache.get(this._key);
  }

  _refresh(refreshToken) {
    const c = this._config;
    // Without a scope the server keeps the granted one; it is only sent for the refresh_token grant.
    const scope = c.grant === 'refresh_token' ? c.scope : undefined;
    return this._grant({ grant_type: 'refresh_token', refresh_token: refreshToken, scope }, {}, refreshToken);
  }

  // Sends a token request and caches the result.
  _grant(params, requestParams, previousRefreshToken) {
    const requestedAtMs = Date.now();
    const data = this._post(
      this._config.tokenUrl,
      { ...params, audience: this._config.audience },
      'oauth2_token',
      requestParams,
    );
    const token = toToken(data, requestedAtMs);
    if (!token.refreshToken && previousRefreshToken) token.refreshToken = previousRefreshToken;
    const entry = this._entry();
    entry.token = token;
    entry.failure = undefined;
    return token;
  }

  _post(url, params, name, requestParams) {
    const c = this._config;
    const body = defined({ ...c.extraParams, ...defined(params) });
    const headers = { Accept: 'application/json' };
    if (c.clientSecret && c.clientAuth === 'basic') {
      const pair = `${encodeURIComponent(c.clientId)}:${encodeURIComponent(c.clientSecret)}`;
      headers.Authorization = `Basic ${encoding.b64encode(pair, 'std')}`;
    } else {
      body.client_id = c.clientId;
      if (c.clientSecret) body.client_secret = c.clientSecret;
    }
    let response;
    try {
      // redirects: 0 keeps credentials away from other URLs; responseType survives discardResponseBodies.
      response = http.post(url, body, {
        headers,
        tags: { name },
        redirects: 0,
        responseType: 'text',
        ...requestParams,
      });
    } catch (_) {
      throw new OAuth2Error(0, 'request_failed');
    }
    // k6 does not throw on a network failure unless the `throw` option is set: status 0.
    if (!response.status) throw new OAuth2Error(0, 'request_failed');
    let data = null;
    try {
      data = JSON.parse(response.body);
    } catch (_) {
      // not JSON: reported below without the body
    }
    if (response.status !== 200 || !data) throw new OAuth2Error(response.status, safeError(data && data.error));
    return data;
  }
}
