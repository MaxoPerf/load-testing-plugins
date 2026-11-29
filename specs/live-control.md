# Live control (Locust and Gatling)

Schemas, version 1.0.0: [`schemas/live-control.openapi.yaml`](schemas/live-control.openapi.yaml),
[`schemas/runtime-state.schema.json`](schemas/runtime-state.schema.json).

## Compatibility (fixed)

Existing scripts depend on `import maxoperf` (`maxoperf.properties`,
`maxoperf.property(key, default)`, `maxoperf.state`) in Locust and on the Java class
`com.maxoperf.gatling.MaxoPerf` (all current public static methods) in Gatling. Both
keep working unchanged, as do the file names and environment variables below. The
Locust helper also keeps writing `locust-control-outcome.json`.

## State file

`$MAXOPERF_RUNTIME_DIR/runtime.json`, written atomically (temp file, fsync, rename):

```json
{"revision": 3, "updatedAtUnixMs": 1780000000000, "properties": {"k": "v"},
 "virtualUsers": 50, "throughputRps": null, "paused": false, "files": []}
```

`revision` is the first key and increases on every change. `null` means "no
override". A missing or malformed file means "change nothing" (never "0 users").
An absent schema version means 1.x; readers tolerate unknown keys.

Environment: `MAXOPERF_RUNTIME_DIR` (default `/work/artifacts/maxoperf-runtime`;
set it yourself elsewhere, the default is normally not writable), Gatling
`-Dmaxoperf.runtime.dir`, Locust activation `MAXOPERF_LIVE_CONTROLS=1`,
`MAXOPERF_LIVE_CONTROLS_POLL_MS`, `MAXOPERF_LIVE_CONTROLS_RAMP_SECONDS`.
Locust activation from a locustfile:
`import maxoperf_locust_live_control; maxoperf_locust_live_control.install()`
(still requires `MAXOPERF_LIVE_CONTROLS=1`).

## HTTP endpoint

The endpoint is only a second *writer* of `runtime.json`; the existing reader applies
the change. There is no second apply path.

| Env | Meaning | Default |
| --- | --- | --- |
| `MAXOPERF_LIVE_CONTROLS_HTTP_PORT` | start the endpoint on this port | unset = no endpoint |
| `MAXOPERF_LIVE_CONTROLS_HTTP_HOST` | bind address | `127.0.0.1` |
| `MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN` | bearer token | unset |

- Non-loopback host without a token: the endpoint does not start, an error is logged,
  the test keeps running.
- The token is trimmed; an empty token means no token.
- Token set: every request needs `Authorization: Bearer <token>` (constant-time
  compare).
- No token (loopback only): the `Host` header must be `localhost`, `127.0.0.1` or
  `[::1]` (with optional port), otherwise `403 {"error":"forbidden_host"}`
  (DNS-rebinding guard). No CORS headers.
- Locust: only the master or a standalone process serves; workers never do.
  Distributed limitation: `virtualUsers` and `paused` apply through the master;
  `properties` and `throughputRps` reach only processes sharing the runtime directory.
- Gatling: the server runs on daemon threads (it never keeps the JVM alive) and
  starts on first use of the helper.
- Port busy or any server error: log, keep the test running.
- If the file `$MAXOPERF_RUNTIME_DIR/externally-managed` exists when the helper would
  start the endpoint, it does not start it (one log line). A supervisor that writes
  `runtime.json` itself creates this file: two writers would lose updates.

## Routes

| Request | Response |
| --- | --- |
| `GET /state` | `200` current document, normalized (see below) |
| `PATCH /state` `{"virtualUsers":50,"paused":false}` | merges, bumps `revision`, writes the file, `200` new document |

Body: `Content-Type: application/json`, at most 64 KiB, keys only from `virtualUsers`
(integer 0 to 1000000 or null), `throughputRps` (finite number >= 0 or null),
`paused` (boolean), `properties` (string to string, at most 100 keys after merging; a
`null` value deletes the key). Unknown keys are rejected: a mistyped key must not
silently do nothing to a running test.

`GET /state` returns a normalized document with every schema field: a field that is
missing, of the wrong type or out of range reads as its default (`revision` 0,
`updatedAtUnixMs` null, `properties` `{}`, `virtualUsers` null, `throughputRps` null,
`paused` false, `files` `[]`). With no state file, or a malformed one, all fields are
at their defaults. Unknown top-level keys are preserved.

## Errors

Both servers send the same status codes, bodies and headers. Checks run in this order:
token or `Host`, path, method, media type, size, body.

| Status | Body | Header |
| --- | --- | --- |
| `400` | `{"error":"invalid_body","detail":"..."}` | |
| `401` | `{"error":"unauthorized"}` | `WWW-Authenticate: Bearer` |
| `403` | `{"error":"forbidden_host"}` | |
| `404` | `{"error":"not_found"}` | |
| `405` | `{"error":"method_not_allowed"}` | `Allow: GET, PATCH` |
| `413` | `{"error":"payload_too_large"}` | |
| `415` | `{"error":"unsupported_media_type"}` | |
| `500` | `{"error":"write_failed"}` (the state file could not be written) | |
| `500` | `{"error":"internal_error"}` (any other server error) | |

## Writing


A PATCH over a missing or malformed
file starts from the empty document with `revision` = highest revision this process
has read or written + 1 (1 if none). An integral number is accepted as `virtualUsers`
(`50` and `50.0`). Unknown top-level keys already in the state file are preserved.
Changes to the schemas are additive only.
