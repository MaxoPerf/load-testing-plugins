# OAuth2 (JMeter and k6)

Flows: `client_credentials`, `password`, `refresh_token`, `authorization_code` + PKCE
(S256) in **scripted** and **interactive** modes, `device_code`. Not supported:
`private_key_jwt`.

Config: `tokenUrl`, `authorizationUrl`, `deviceAuthorizationUrl`, `clientId`,
`clientSecret`, `clientAuth` (`basic` default, `post`), `scope`, `audience`,
`username`, `password`, `refreshToken`, `redirectUri`, `extraParams`. The k6 config
adds `grant`.

- Scripted PKCE: the plugin returns the authorization URL (with `state`,
  `code_challenge`); the user's script performs the login-page requests; the plugin
  takes the final redirect URL, checks `state`, extracts `code`, exchanges it. Per
  virtual user.
- Interactive PKCE: once at test start, a listener on a loopback redirect URI receives
  the code after a human logs in; the URL is printed. The resulting refresh token is
  shared.
- Device code: print verification URL and user code at test start, poll at the
  server's `interval` (honour `authorization_pending`, `slow_down`), until approval or
  `expires_in`.
- Refresh when remaining lifetime < max(10 s, min(60 s, 10 % of `expires_in`)). Use
  the refresh token when present, else re-run the grant. Without `expires_in`, no
  proactive refresh.
- Cache key: token URL, grant, client id, client auth method, scope, audience,
  username, extra params, SHA-256 of client secret, of password and of the configured
  refresh token. In JMeter, the key of interactive and device logins also includes the
  element name (`refName`) and the authorization URL. One in-flight refresh per key.
  Tokens living 10 s or less are refetched on every use.
- A failed proactive refresh keeps using the current token while it has not expired.
- JMeter: the cache is JVM-wide (shared across threads, per injector). A JMeter
  function cannot fail a sample, so the config element also asserts: the dependent
  request is sent with an empty token and marked failed.
- Failure: error with status and the `error` field, never secrets or tokens. Failures
  are cached 5 s per key so thousands of users do not hammer the identity server.

k6 limitations (pure JavaScript): the cache is per virtual user (`setup()` may seed a
token); a configured shared refresh token breaks on identity servers that rotate
refresh tokens; the 5 s negative cache is per VU; interactive PKCE runs through a CLI
before the test; device flow needs a raised `setupTimeout`; the library is imported by
file path or URL.

Token file written by the k6 CLI:
[`schemas/oauth2-token.schema.json`](schemas/oauth2-token.schema.json) (version 1.0.0,
additive changes only).

## Mock server (testkit)

Client `mock-client` / `mock-secret`, public client `mock-public`, users `alice` /
`wonderland` and any `user<N>` / `pw<N>`. Endpoints are on the testkit HTTP port.

| Request | Behaviour |
| --- | --- |
| `POST /oauth/token` | the grants above; scope token `ttl:<s>` sets `expires_in`; `ttl:none` omits it |
| `GET /oauth/authorize` | HTML login form posting to `/oauth/login` with hidden `request_id` |
| `POST /oauth/login` (form: `request_id`, `username`, `password`) | `302` to `redirect_uri?code=..&state=..` |
| `POST /oauth/device_authorization` | `device_code`, `user_code`, `verification_uri`, `interval=1`, `expires_in=60` |
| `POST /oauth/device/approve` (form: `user_code`) | approves |
| `GET /oauth/protected` | `200 {"sub":..}` with a live Bearer token, else `401` |
| `GET /oauth/stats`, `POST /oauth/stats/reset` | `{"tokenRequests":{"<grant>":n}}`, counting every token request, failed ones included |

- PKCE S256 is required and verified. Redirect URIs `http://127.0.0.1:*/callback` and
  `https://example.test/callback` are allowed.
- Scope token `fail:<error>` makes the token endpoint return `400 {"error":"<error>"}`.
- The device grant is `urn:ietf:params:oauth:grant-type:device_code` (also the stats
  key). `client_credentials` returns no refresh token and its `sub` is the client id;
  `mock-public` may not use it. Refresh tokens are not rotated out: old ones stay
  valid. A refresh keeps the original scope unless one is sent.
