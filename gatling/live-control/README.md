# MaxoPerf live control for Gatling

Change virtual users, request rate, pause and properties of a **running** Gatling simulation, with
`curl` or by writing a file.

Gatling open source cannot change a running injection profile from outside. This helper gives your
simulation live values to read: inject a fixed pool of users once, then let each iteration ask how
many should work and how fast. A simulation that does not read them is unaffected. Arrival-rate
injection (`constantUsersPerSec` and friends) cannot be changed.

One jar, no dependencies, Java 11+. Works without MaxoPerf; it sends nothing anywhere.

## Install

Download the jar from the GitHub release and check it against `SHA256SUMS`:

```bash
base=https://github.com/MaxoPerf/load-testing-plugins/releases/download/gatling-live-control-v0.1.0
curl -fLO "$base/maxoperf-gatling-live-control-0.1.0.jar"
curl -fLO "$base/SHA256SUMS"
sha256sum -c SHA256SUMS
```

Put it on the simulation's compile and run classpath: the `lib/` directory of a Gatling bundle, or
your build tool's local-file test dependency.

## Example

Java:

```java
import com.maxoperf.gatling.MaxoPerf;

scenario("live-controlled")
    .during(Duration.ofMinutes(10))
    .on(
        doIfOrElse(s -> MaxoPerf.admitted(s.userId()))
            .then(pace(s -> MaxoPerf.pace()).exec(http("get").get("/")))
            .orElse(pause(Duration.ofSeconds(1))))
    .injectOpen(atOnceUsers(maxUsers));
```

Scala:

```scala
import com.maxoperf.gatling.MaxoPerf

scenario("live-controlled").during(10.minutes) {
  doIfOrElse(s => MaxoPerf.admitted(s.userId)) {
    pace(_ => MaxoPerf.paceMillis().millis).exec(http("get").get("/"))
  } {
    pause(1.second)
  }
}.inject(atOnceUsers(maxUsers))
```

Read values **inside** the lambda. `pace(MaxoPerf.pace())` is evaluated once, when the simulation is
built, and never changes.

`admitted(userId)` assumes a fixed pool: user ids `1..virtualUsers` work, the others idle until the
target rises again. Run the simulation, then:

```bash
export MAXOPERF_RUNTIME_DIR="$PWD/runtime"        # before starting Gatling
export MAXOPERF_LIVE_CONTROLS_HTTP_PORT=6565      # before starting Gatling

curl localhost:6565/state
curl -X PATCH localhost:6565/state -H 'Content-Type: application/json' \
  -d '{"virtualUsers":50,"throughputRps":20,"properties":{"path":"/search"}}'
curl -X PATCH localhost:6565/state -H 'Content-Type: application/json' -d '{"paused":true}'
```

Complete simulations are in [`examples/`](examples); `TARGET_URL=... examples/run.sh` runs the Java
one in Docker and steers it.

## Where values come from

The helper reads `$MAXOPERF_RUNTIME_DIR/runtime.json`, at most every 250 ms:

```json
{"revision": 3, "updatedAtUnixMs": 1780000000000, "properties": {"k": "v"},
 "virtualUsers": 50, "throughputRps": null, "paused": false, "files": []}
```

You may write it yourself (write a temp file, then rename it over `runtime.json`) or let the HTTP
endpoint write it. `null` means "no override". A missing or unreadable file changes nothing: it
never means zero users. Until a value is set, the start-time one applies.

**Set `MAXOPERF_RUNTIME_DIR`** outside MaxoPerf: the default, `/work/artifacts/maxoperf-runtime`,
is normally not writable, and the endpoint does not start if it cannot use the directory.

| Setting | Meaning | Default |
| --- | --- | --- |
| `-Dmaxoperf.runtime.dir` / `MAXOPERF_RUNTIME_DIR` | directory of `runtime.json` | `/work/artifacts/maxoperf-runtime` |
| `-Dmaxoperf.runtime.poll.ms` | how often the file is re-read | `250` |
| `-Dmaxoperf.vus`, `MAXOPERF_START_VUS`, else `-DpeakLoad`, `-Dconcurrency`, `-Dusers` | start-time virtual users | unbounded |
| `-Dmaxoperf.throughput`, `MAXOPERF_START_THROUGHPUT_RPS`, else `-Dthroughput`, `-DtargetRps` | start-time requests per second | unlimited |
| `MAXOPERF_LIVE_CONTROLS_HTTP_PORT` | start the HTTP endpoint on this port | unset: no endpoint |
| `MAXOPERF_LIVE_CONTROLS_HTTP_HOST` | bind address | `127.0.0.1` |
| `MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN` | bearer token | unset |

Pacing needs to know how many users share the rate. If no start-time or live user count is known, the
rate is not enforced and `MaxoPerf.describe()` says so.

## API

`com.maxoperf.gatling.MaxoPerf`, all static:

| Member | Returns |
| --- | --- |
| `int vus()` | virtual-user target, or `VUS_UNBOUNDED` |
| `double throughputRps()` | requests per second; `0` is unlimited |
| `Duration pace()`, `long paceMillis()` | iteration pace that gives that rate; zero is no pacing |
| `Optional<String> property(key)`, `String property(key, default)` | live property, else system property, else environment (`key` or `UPPER_SNAKE`) |
| `boolean paused()` | paused |
| `boolean admitted(userId)` | not paused and `userId` within the target |
| `boolean admitted()` | not paused and the target is not zero |
| `long revision()` | revision of the state in use, `0` before the first change |
| `String describe()` | one-line diagnostic |

## HTTP endpoint

The endpoint starts on the **first call to the helper**, on daemon threads, and only rewrites
`runtime.json`.

| Request | Response |
| --- | --- |
| `GET /state` | `200` current document: every field present, one of a wrong type or out of range shown as its default, unknown keys kept |
| `PATCH /state` | merges, bumps `revision`, writes the file, `200` new document |

`PATCH` needs `Content-Type: application/json`, at most 64 KiB, and only these keys: `virtualUsers`
(integer 0 to 1000000, or `null`), `throughputRps` (number >= 0, or `null`), `paused` (boolean),
`properties` (strings, at most 100 after merging; `null` deletes a key). Errors: `400`, `401`,
`403`, `404`, `405` (with `Allow`), `413`, `415`, `500`, with a JSON `error` field. Schema:
[`live-control.openapi.yaml`](../../specs/schemas/live-control.openapi.yaml).

Security:

- Binds to `127.0.0.1` by default. A non-loopback host is refused unless a token is set.
- With a token, every request needs `Authorization: Bearer <token>`. The connection is plain HTTP:
  keep it on a trusted network or put TLS in front.
- The token is trimmed; an empty one means no token. `401` carries `WWW-Authenticate: Bearer`.
- A request not finished within 5 seconds is disconnected.
- Without a token, the `Host` header must be `localhost`, `127.0.0.1` or `[::1]`. No CORS headers.

The endpoint is not started (one `[maxoperf]` line on stderr, the test keeps running) when the port
is busy or invalid, the directory is not writable, or `$MAXOPERF_RUNTIME_DIR/externally-managed`
exists, which a supervisor that writes `runtime.json` itself creates.

## Tool versions

| Tool | Tested |
| --- | --- |
| Gatling | 3.9.5 and 3.16.1 |
| Java | 17 (jar targets 11) |

## Build and test

`scripts/test.sh gatling/live-control` and `gatling/live-control/build.sh <outdir>` from the
repository root; both need only Docker.

Gatling is a trademark of Gatling Corp. This plugin is independent and is not endorsed by Gatling Corp.

Run it at scale on [MaxoPerf](https://www.maxoperf.com).
