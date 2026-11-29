# Live control for Locust

Change the number of users, pause, resume and change properties of a **running** Locust test,
without restarting it. Works with `--headless`, standalone and distributed.

## Install

From the GitHub release:

```sh
pip install https://github.com/MaxoPerf/load-testing-plugins/releases/download/locust-live-control-v0.1.0/maxoperf_locust_live_control-0.1.0-py3-none-any.whl
```

## Use

The order matters: `install()` registers the `maxoperf` module name.

```python
import maxoperf_locust_live_control
maxoperf_locust_live_control.install()   # returns False and does nothing unless MAXOPERF_LIVE_CONTROLS=1
try:
    import maxoperf                      # only resolves after an active install()
except ImportError:                      # MAXOPERF_LIVE_CONTROLS is not 1
    maxoperf = None

from locust import HttpUser, task

class Visitor(HttpUser):
    @task
    def visit(self):
        self.client.get(maxoperf.property("path", "/") if maxoperf else "/")
```

```sh
export MAXOPERF_LIVE_CONTROLS=1
export MAXOPERF_RUNTIME_DIR=$(mktemp -d)      # a fresh directory for every run
export MAXOPERF_LIVE_CONTROLS_HTTP_PORT=8099
locust -f locustfile.py --headless -u 10 -r 10 -H http://localhost:8080
```

```sh
curl http://127.0.0.1:8099/state
curl -X PATCH http://127.0.0.1:8099/state -H 'Content-Type: application/json' \
  -d '{"virtualUsers": 50, "properties": {"path": "/health", "old": null}}'
curl -X PATCH http://127.0.0.1:8099/state -H 'Content-Type: application/json' -d '{"paused": true}'
```

A runnable script is in [`examples/locustfile.py`](examples/locustfile.py).

Public names: `install()`, and after it `maxoperf.property(key, default)`, `maxoperf.properties`
(always the same dict, updated in place) and `maxoperf.state`.

## Options

| Environment variable | Meaning | Default |
| --- | --- | --- |
| `MAXOPERF_LIVE_CONTROLS` | `1` activates the package | unset = inert |
| `MAXOPERF_RUNTIME_DIR` | directory of the state file | `/work/artifacts/maxoperf-runtime` |
| `MAXOPERF_LIVE_CONTROLS_POLL_MS` | how often the state file is read | `500` |
| `MAXOPERF_LIVE_CONTROLS_RAMP_SECONDS` | time over which a user change is spread | `1.0` |
| `MAXOPERF_LIVE_CONTROLS_HTTP_PORT` | start the HTTP endpoint on this port | unset = no endpoint |
| `MAXOPERF_LIVE_CONTROLS_HTTP_HOST` | bind address | `127.0.0.1` |
| `MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN` | bearer token | unset |

Set `MAXOPERF_RUNTIME_DIR` yourself: the default is normally not writable, and a `runtime.json`
left over from an earlier run is applied when the test starts.

## The state file

`$MAXOPERF_RUNTIME_DIR/runtime.json` is the only control channel. You can write it yourself instead of
using HTTP (write a temporary file, then rename it over the old one, and increase `revision` every
time):

```json
{"revision": 3, "updatedAtUnixMs": 1780000000000, "properties": {"k": "v"},
 "virtualUsers": 50, "throughputRps": null, "paused": false, "files": []}
```

`null` means "no override". A missing or malformed file changes nothing. What was applied is
written to `locust-control-outcome.json`; diagnostics go to `locust-control.log` in the same
directory (while no state file exists, a line is added at every poll).

### When a change is applied

- A change of users or pause is applied once the test has started. Until then (for example a
  `runtime.json` that exists before Locust starts, a web UI test not started or already stopped, or
  a master without a connected worker) it stays pending and no outcome is written for it.
- Pause scales the test to zero users and resume scales it back. The test is not stopped, so
  statistics, failures and the exit code cover the whole run, `test_stop` / `test_start` do not fire,
  and `--run-time` keeps counting. `--reset-stats` still resets after the first ramp-up only.
- The outcome is written once the running user count matches the request. While users are still
  finishing their tasks (`--stop-timeout`) no new ramp is sent, so the change stays pending until
  they are gone; a later change replaces an earlier one. A master also finishes the ramp it is
  sending before it takes the next one. If the count still differs after three
  ramps (for example users that stop themselves) the outcome says `"applied": false`.
  No ramp is sent again until `virtualUsers` or `paused` changes; a later revision that changes only
  properties is `"applied": true`, with `userCount` the number of users actually running.
- With a `LoadTestShape` the shape owns the user count: `virtualUsers` and `paused` are not applied,
  and every revision with a non-null `virtualUsers` or `"paused": true` gets `"applied": false` with
  the reason (set `virtualUsers` to `null` to clear it). Properties still work.

`throughputRps` is not applied by this package. It is only visible as
`maxoperf.state["throughputRps"]` for your script to use.

## HTTP endpoint

`GET /state` returns the current document, with every field present: a value in the file that is
unusable reads as that field's default. `PATCH /state` merges `virtualUsers` (0 to 1000000 or
null), `throughputRps` (number >= 0 or null), `paused` (boolean) and `properties` (strings; `null`
deletes a key; at most 100 keys) into the file and returns the new document. Unknown keys are
rejected. Bodies are `application/json`, at most 64 KiB. The schema is in
[`specs/schemas/live-control.openapi.yaml`](https://github.com/MaxoPerf/load-testing-plugins/blob/main/specs/schemas/live-control.openapi.yaml).

The endpoint is off by default. Without a token it binds loopback addresses only and requires a
`localhost`, `127.0.0.1` or `[::1]` `Host` header. To expose it, set a token:

```sh
export MAXOPERF_LIVE_CONTROLS_HTTP_HOST=0.0.0.0
export MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN=$(openssl rand -hex 32)
curl -H "Authorization: Bearer $MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN" http://loadgen.example:8099/state
```

The endpoint speaks plain HTTP: use it only on a network you trust, or behind TLS. If it cannot
start (busy port, no token on a public address), an error is logged and the test continues.

A tool that manages the runtime directory itself can create the file `externally-managed` there
before the test starts: the endpoint is then not started, so that tool stays the only writer.

## Distributed runs

Only the master (or a standalone process) serves HTTP and changes the user count; with
`--processes` or `--master`, `virtualUsers` and `paused` apply through the master. `properties` and
`throughputRps` reach only processes that share the runtime directory.

## Versions

| Python | Locust |
| --- | --- |
| 3.11 | 2.47.0 |
| 3.13 | latest 2.x |

`locust>=2.38` is required.

## Run it at scale on MaxoPerf

[Run it at scale on MaxoPerf](https://www.maxoperf.com).

Apache-2.0.
