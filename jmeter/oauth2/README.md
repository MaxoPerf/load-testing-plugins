# OAuth2 Token plugin for Apache JMeter

Gets OAuth2 access tokens for your requests, shares them between all threads and refreshes them
before they expire. One config element plus three functions; no Groovy.

Tested with Apache JMeter 5.5 and 5.6.3 on Java 17 (the jar targets Java 11). It uses the HTTP and
JSON libraries bundled with JMeter, so there is nothing else to install.

## Install

Copy the release jar into `lib/ext` of your JMeter and restart it:

```sh
curl -fLO https://github.com/MaxoPerf/load-testing-plugins/releases/download/jmeter-oauth2-v0.1.0/maxoperf-jmeter-oauth2-0.1.0.jar
cp maxoperf-jmeter-oauth2-0.1.0.jar "$JMETER_HOME/lib/ext/"
```

Build it yourself (needs Docker): `jmeter/oauth2/build.sh <outdir>`.

![The OAuth2 Token element in the JMeter GUI](screenshot.png)

## Quick start

1. Add **Config Element > OAuth2 Token (MaxoPerf)** at **Test Plan level**.
2. Set `refName` (for example `api`), `tokenUrl`, `clientId`, `clientSecret`.
3. Add an HTTP Header Manager to the protected requests:
   `Authorization: Bearer ${__maxoperfOAuth2Token(api)}`

See [`examples/client-credentials.jmx`](examples/client-credentials.jmx) and
[`examples/pkce-scripted.jmx`](examples/pkce-scripted.jmx).

The element must be at Test Plan level, or otherwise above (in scope of) every request that uses its
token. It is also what marks failed requests: outside its scope a failed token only gives an empty
header.

## Options

All values accept `${__P()}`. They are read **once at test start**, so per-thread variables (a CSV
Data Set) do not work in the element; use the function arguments for per-user passwords.

| Option | Meaning | Default |
| --- | --- | --- |
| `refName` | Name used by the functions; required, unique (the element's label is not used) | |
| `grantType` | `client_credentials`, `password`, `refresh_token`, `authorization_code_scripted`, `authorization_code_interactive`, `device_code` | `client_credentials` |
| `tokenUrl` | Token endpoint | |
| `clientId`, `clientSecret` | An empty secret means a public client (`client_id` goes in the body) | |
| `clientAuth` | `basic` or `post` | `basic` |
| `scope`, `audience` | | |
| `username`, `password` | `password` grant | |
| `refreshToken` | `refresh_token` grant | |
| `authorizationUrl` | Both authorization code grants | |
| `redirectUri` | Required for scripted; interactive accepts only `http://127.0.0.1` or `http://localhost` | interactive: `http://127.0.0.1:0/callback` (random port) |
| `deviceAuthorizationUrl` | `device_code` grant | |
| `extraParams` | One `key=value` per line, added to authorize, device and token requests | |
| `interactiveTimeoutSeconds` | How long to wait for the interactive login | `300` |

## Functions

| Function | Returns |
| --- | --- |
| `${__maxoperfOAuth2Token(refName)}` | The current access token, or empty on failure |
| `${__maxoperfOAuth2Token(refName,username,password)}` | The same for one user (`password` grant only) |
| `${__maxoperfOAuth2AuthUrl(refName)}` | This user's scripted PKCE authorization URL; unchanged until exchanged |
| `${__maxoperfOAuth2Exchange(refName,redirectUrl)}` | Checks `state`, exchanges the code, returns this user's token; the same URL again does not exchange twice |

Spaces around `refName`, `username` and `redirectUrl` are ignored. `password` is used exactly as
written, so put no space after the comma before it.

## Flows

- **Client credentials, password, refresh token:** the first use fetches the token.
- **Scripted authorization code + PKCE** (one login per virtual user): request
  `${__maxoperfOAuth2AuthUrl(web)}`, submit your login page with ordinary samplers with *Follow
  Redirects* off, extract the `Location` header into a variable (match the name case-insensitively, as in
  `(?i)Location:\s*(\S+)`: many servers and proxies send `location:`), then use
  `${__maxoperfOAuth2Exchange(web,${redirect})}`. Later requests can use
  `${__maxoperfOAuth2Token(web)}`. Do not put a Header Manager using the token above the login
  requests themselves, or they are marked failed (there is no token yet).
- **Interactive authorization code + PKCE:** at test start the plugin prints
  `Open this URL to log in: ...` (console and `jmeter.log`) and waits for the browser to return to a
  loopback listener on the same machine. Works with `jmeter -n`. On a remote machine, forward the
  port (set a fixed port in `redirectUri`).
- **Device code:** at test start the plugin prints `Visit ... and enter code ...` and polls until you
  approve or the code expires. A poll that gets no connection, a timeout, 429 or 5xx is retried with
  a longer pause (up to 30 s) until the code expires; TLS and configuration errors end the login at
  once. Works with `jmeter -n`.

Interactive and device logins block the test start. If they fail, they stay failed for the whole run.

## Caching, refresh and failures

- The cache lives in one JVM: all threads share a token. In distributed testing each engine fetches
  its own, and interactive or device logins happen **once per engine**, printed in that engine's output.
- Configurations share a token only if token URL, grant, client id, client authentication, scope,
  audience, username, extra parameters, client secret, password and refresh token are all equal.
  Interactive and device logins are never shared between elements: each `refName` has its own login.
- A token is refreshed when its remaining lifetime drops below
  `max(10 s, min(60 s, 10% of expires_in))`, with the refresh token when there is one, else by running
  the grant again (client credentials and password only). Tokens living 10 s or less are therefore
  **fetched again on every use**. Without `expires_in` there is no proactive refresh.
- When a token cannot be obtained, the request is **still sent, with an empty token, and then marked
  failed** with `OAuth2 token error [refName]: status=... error=...`. `status` is the HTTP status,
  `connect_error`, `timeout`, or `0` for a problem found without a request. The failure is cached for
  5 s, so a broken identity server is not hammered. The test keeps running.
- A thread waiting for another thread's token request waits at most 65 s (`status=timeout`) and is
  released when JMeter interrupts it.
- Token requests have a 30 s deadline for the whole request, do not follow redirects, verify TLS, and honour the standard
  Java `javax.net.ssl.*` and `http(s).proxy*` system properties.

## Secrets

The plugin never writes secrets, tokens, codes or response bodies to results, errors or logs. Two
things JMeter itself does can expose them:

- DEBUG logging of `org.apache.jmeter.testbeans` prints the element's property values, secrets included.
- An XML result file that saves request headers records the `Authorization: Bearer` header you configured.

Pass secrets in a property file (`-q secrets.properties`), not with `-J`: JMeter logs `-J` values.
The password fields are only masked in the GUI; the saved `.jmx` holds what you typed, so prefer
`${__P(...)}` (for an optional one `${__P(name,)}`: without a default JMeter substitutes `1`).

---

[Run it at scale on MaxoPerf](https://www.maxoperf.com).
