# OAuth2 for k6

`maxoperf-k6-oauth2` gets, caches and refreshes OAuth2 tokens inside a k6 script. It is
one JavaScript file with no dependencies: no extension, no custom k6 binary, no
telemetry. A small Node CLI does the interactive PKCE login before a test.

## Install

Download the single file from the
[release](https://github.com/MaxoPerf/load-testing-plugins/releases/tag/k6-oauth2-v0.1.0)
and put it next to your script:

```bash
curl -fLO https://github.com/MaxoPerf/load-testing-plugins/releases/download/k6-oauth2-v0.1.0/maxoperf-k6-oauth2.js
```

```js
import { OAuth2Client } from './maxoperf-k6-oauth2.js';
```

Or, to get the types, examples and login CLI as well, install the release tarball:

```bash
npm install https://github.com/MaxoPerf/load-testing-plugins/releases/download/k6-oauth2-v0.1.0/maxoperf-k6-oauth2-0.1.0.tgz
```

k6 does not resolve `node_modules`, so import by path:

```js
import { OAuth2Client } from './node_modules/maxoperf-k6-oauth2/index.js';
```

Releases include `SHA256SUMS`.

## Minimal example

```js
import http from 'k6/http';
import { OAuth2Client } from './maxoperf-k6-oauth2.js';

const auth = new OAuth2Client({
  grant: 'client_credentials',
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
  scope: 'api',
});

export default function () {
  http.get(__ENV.API_URL, { headers: auth.header() });
}
```

Runnable scripts for every flow are in [`examples/`](examples). They import
`../index.js`; change the path if you copied them elsewhere.

## Options

| Option | Needed for | Meaning |
| --- | --- | --- |
| `grant` | all | `client_credentials`, `password`, `refresh_token`, `authorization_code`, `device_code` |
| `tokenUrl` | all | token endpoint |
| `clientId` | all | client id |
| `clientSecret` | confidential clients | without it the client is public and `client_id` is sent in the body |
| `clientAuth` | optional | `basic` (default) or `post` |
| `scope`, `audience` | optional | sent when set |
| `username`, `password` | `password` | resource owner credentials |
| `refreshToken` | `refresh_token` | the starting refresh token |
| `authorizationUrl`, `redirectUri` | scripted PKCE | authorization endpoint and registered redirect URI |
| `deviceAuthorizationUrl` | `device_code` | device authorization endpoint |
| `extraParams` | optional | object added to authorization, device and token requests |

An unknown option or a missing required one throws an error naming it.
`private_key_jwt` is not supported.

## API

| Member | Behaviour |
| --- | --- |
| `token()` | the cached token, refreshed or requested again when needed |
| `header()` | `{ Authorization: 'Bearer ...' }` from `token()` |
| `seed(token)` | puts a token from `setup()` or the CLI file into this VU's cache; an older one than the cached token is ignored, so calling it every iteration is safe |
| `authorizationRequest()` | scripted PKCE step 1: `{ url, state, codeVerifier }` |
| `exchangeRedirect(request, redirectUrl)` | scripted PKCE step 2: checks `state`, exchanges the code |
| `deviceLogin({ onPrompt })` | device flow; `onPrompt` gets `{ verificationUri, verificationUriComplete, userCode, expiresIn }` and defaults to `console.log` |

A token is `{ accessToken, tokenType, refreshToken?, expiresAtMs?, refreshAtMs?, scope?, idToken? }`.

Failures throw `OAuth2Error` with `status` (0 when there was no response) and `error`,
for example `oauth2 request failed: status=401 error=invalid_client`. Secrets, tokens
and response bodies are never part of it. `error` is also `login_required`,
`state_mismatch`, `invalid_redirect`, `invalid_response`, `request_failed` or
`expired_token` when the library detects the problem itself.

## Caching and refresh

- A token is refreshed when its remaining lifetime is below
  `max(10 s, min(60 s, 10 % of expires_in))`. A token that lives 10 s or less is
  requested on every use. Without `expires_in` there is no proactive refresh.
- The refresh token is used when present; otherwise the grant runs again. If a refresh
  gets `invalid_grant` with `client_credentials` or `password`, the grant runs once.
- `authorization_code` and `device_code` tokens without a refresh token are used until
  they expire; then `login_required`.
- A failed token request is remembered for 5 s and not repeated in that time.
- While the cached token has not expired, a failed refresh keeps using it; the error is
  thrown once it has expired.
- Device polls that meet a network error, a 429 or a 5xx are retried with a growing
  pause (up to 30 s) until the code expires.

## Interactive login (PKCE)

Log in once in a browser before the test. The CLI needs Node 18.3 or later; run it from
the installed package:

```bash
export CLIENT_SECRET=...   # only for confidential clients
node node_modules/maxoperf-k6-oauth2/bin/login.mjs \
  --authorization-url https://idp.example.com/authorize \
  --token-url https://idp.example.com/token \
  --client-id my-client --client-secret-env CLIENT_SECRET \
  --scope "openid offline_access"
```

It prints the authorization URL, receives the redirect on the loopback address and
writes `maxoperf-oauth2-token.json` (mode 0600). Tokens are never printed.

| Flag | Default |
| --- | --- |
| `--authorization-url`, `--token-url`, `--client-id` | required |
| `--client-secret-env NAME` | none (the secret is never passed as an argument) |
| `--client-auth basic\|post` | `basic` |
| `--scope`, `--audience`, `--param k=v` (repeatable) | none |
| `--redirect-uri` | `http://127.0.0.1:0/callback` (port 0 picks a free port; loopback only) |
| `--out` | `maxoperf-oauth2-token.json` |
| `--timeout` | 300 seconds to wait for the redirect; the token request gets the same, at most 30 |

Exit code: 0 success, 1 failure or timeout, 2 usage.

In the script, use `grant: 'authorization_code'`,
`const seed = JSON.parse(open('./maxoperf-oauth2-token.json'))` (path relative to the
script) and call `auth.seed(seed)` before `auth.header()`. See
[`examples/pkce-interactive.js`](examples/pkce-interactive.js).

## Limitations

These follow from k6 being a pure JavaScript runtime per virtual user (VU).

- **The cache is per VU.** Each VU requests and refreshes its own token, and the 5 s
  failure memory is per VU too.
- **Rotating refresh tokens break shared seeds.** A configured `refreshToken`, or one
  seeded from `setup()` or the CLI file, is used by every VU. A server that rotates
  refresh tokens answers `invalid_grant` from the second VU and may revoke them all.
  Use a client without rotation, or an access token that outlives the test.
- **Device flow needs a longer `setupTimeout`** (k6 default: 60 s), for example
  `export const options = { setupTimeout: '10m' }`.
- **Interactive PKCE runs before the test**, through the CLI, not inside it.
- **Import by file path or URL**, not by package name.
- **`setup()` data is visible to `handleSummary`** as `setup_data`. Do not write it to
  a file or report when it holds tokens.
- **`--http-debug=full` prints token requests and responses**, secrets included.
- **Token requests are ordinary k6 requests.** They appear in `http_reqs` and
  durations, tagged `name: oauth2_token` or `oauth2_device`. To keep thresholds about
  your API only, tag your requests and scope the threshold, for example
  `http_req_duration{name:my_api}: ['p(95)<500']`. Device polls answered with 400
  while approval is pending are not counted as failed.

## Versions

| k6 | Status |
| --- | --- |
| 1.8.1 | tested |
| 2.4.0 | tested |

Tests: `scripts/test.sh k6/oauth2` from the repository root (needs Docker).

## Run it at scale on MaxoPerf

[Run it at scale on MaxoPerf](https://www.maxoperf.com).

Apache-2.0. An independent library for k6; not endorsed by the k6 project or its
owners.
