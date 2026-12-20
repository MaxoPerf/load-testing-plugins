# Locust AI runtime assertions and decisions

Use `evaluate` inside a Locust request to check a completed API response against a
reviewed instruction. The MiniPerf host owns instructions, provider credentials
and call budgets. Locust receives step IDs and a short-lived loopback grant.

## Build and test

From the repository root with Docker and Bash available, run

```bash
locust/ai-runtime/test.sh
locust/ai-runtime/build.sh ./dist
```

## Run one check locally

The example uses a local HTTP server and a deterministic decision provider so
you can exercise the bridge without an AI account. Use Node.js 22.18 or newer,
Locust 2.47 and a version of `@maxoperf/miniperf` exporting `startApiRuntimeBridge`.
In a clean example directory, copy `plugin.ts` from this folder, install the
dependencies and generate the Python module.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install locust==2.47.0
npm install @maxoperf/miniperf
node --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { locustRuntimePlugin } from './plugin.ts';
writeFileSync('miniperf_runtime.py', locustRuntimePlugin(['book.title'], 5000));
JS
```

Save this as `locustfile.py`. Import the generated module at file scope so its
listeners register before Locust initializes. This example runs one task with
one user and then quits.

```python
import gevent
from locust import HttpUser, task
from locust.exception import StopUser
from miniperf_runtime import evaluate


class Reader(HttpUser):
    @task
    def read(self):
        try:
            with self.client.get("/book", catch_response=True, allow_redirects=False,
                                 timeout=5) as response:
                if response.status_code != 200:
                    response.failure("Expected HTTP 200")
                    return
                evaluate("book.title", response, 1, 0, "catalog")
                response.success()
        finally:
            gevent.spawn(self.environment.runner.quit)
        raise StopUser()
```

Save the host as `run.mjs`. It grants one check and passes only the bridge
settings and local process paths to the Locust child.

```js
import { execFile } from 'node:child_process';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { promisify } from 'node:util';
import { startApiRuntimeBridge } from '@maxoperf/miniperf';

const bridge = await startApiRuntimeBridge({
  steps: [{ scenario: 'catalog', stepId: 'book.title', instruction: 'The title must be Forest.' }],
  allowRuntime: true, maxCalls: 1, maxCallsPerUser: 1, parallelism: 1,
  timeoutMs: 3000, signal: new AbortController().signal,
  onReceipt: receipt => console.log(receipt.outcome),
  provider: {
    async decideApi(instruction, observation) {
      const { title } = JSON.parse(observation.response.body);
      return {
        schemaVersion: 2, kind: 'assertion', observationId: observation.observationId,
        outcome: title === 'Forest' ? 'pass' : 'fail',
      };
    },
  },
});
const server = createServer((req, res) => {
  res.writeHead(200, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify({ title: 'Forest' }));
});
try {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const { stderr } = await promisify(execFile)('locust', [
    '-f', 'locustfile.py', '--headless', '--only-summary', '-u', '1',
    '--host', 'http://127.0.0.1:' + server.address().port,
  ], {
    env: { PATH: process.env.PATH, HOME: process.env.HOME, ...bridge.environment },
    timeout: 15000,
  });
  process.stderr.write(stderr);
} catch (error) {
  process.stderr.write(error.stderr || 'Locust failed\n');
  process.exitCode = 1;
} finally {
  server.close();
  await bridge.close();
}
```

Run `node run.mjs`. Expect one `passed` receipt and one HTTP sample. Change
the server's title to `Ocean` and rerun to see `assertion_failed` and a nonzero
exit. To use an AI provider, replace `decideApi` with an adapter that evaluates
the instruction against the observation, honors its third argument (an abort
signal), and returns the same decision shape. Review the destination, evidence
and budget before allowing a provider call.

## Native contract

- Generate with distinct step IDs and an integer timeout of 1–120000 ms.
  Each ID is 1–128 ASCII letters, digits, underscores, dots or hyphens and
  begins with a letter, digit or underscore.
- Call `evaluate(step_id, response, vu, iteration, scenario)` once per check
  before leaving the `catch_response=True` block. Use a stable positive user
  number and zero-based iteration. Increment the iteration even after a
  failed check. The bridge rejects a replayed identity.
- Use `HttpUser` or `FastHttpUser` and a fully consumed UTF-8 body up to 32 KiB.
  Supported media types are plain text, JSON and `application/*+json`. A missing
  content type is allowed. Keep sensitive data out of response bodies.
- The worker sends status, body and check identity to `127.0.0.1` using
  `MINIPERF_RUNTIME_PORT` and `MINIPERF_RUNTIME_TOKEN`. Target headers stay local.
  Keep the host in the worker's network namespace and never log the token.
  Bridge traffic adds no extra Locust HTTP sample.
- Pass through the bridge's `MINIPERF_RUNTIME_PROTOCOL` setting. An unset
  variable or `1` uses `POST /evaluate`. With `2`, the worker sends each
  observation to `POST /v2/evaluate` with a fresh random 32-character lowercase
  hex `X-MiniPerf-Attempt`. The bridge must echo that value exactly once
  and return only `{"outcome":"pass"}` or `{"outcome":"fail"}`. Keep attempt
  values out of logs. Empty or unknown versions stop the test before dispatch.
  A missing, duplicate or mismatched echo stops the test without retry or fallback.
- A failed assertion marks the request failed and ends the current task.
  Invalid evidence, a timeout or a bridge error stops the test. Let Locust
  handle these exceptions.


## Choose a branch with version 3

Keep `locustfile.py`, `requests.json` and `miniperf_runtime.py` from the same
MiniPerf export. Use a host that grants `aiControlV1`. The launcher supplies
the port, token and `MINIPERF_RUNTIME_PROTOCOL=3`. The assertion launcher
above supports the earlier protocols. The worker verifies its grant before
the first application request.

To generate only the control module, copy `plugin.ts` to a new directory
and run the following command. The empty list means no separate assertions.

```bash
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { locustRuntimePlugin } from './plugin.ts';
writeFileSync('miniperf_runtime.py', locustRuntimePlugin([], 5000, true));
JS
```

For example, a host can hold the question for `ready` and evaluate the order
response. A boolean false selects `pending`. A string or missing
acknowledgement stops execution.

```python
from miniperf_runtime import run_controls

def request(step_id):
    return {"kind": "request", "stepId": step_id}

control = [
    request("order"),
    {"kind": "if", "id": "ready", "path": "steps[1]",
     "children": {"then": [request("receipt")], "else": [request("pending")]}},
]
```

Call `run_controls(control, user, iteration, send)` once per task. Use
one-based user and per-user iteration numbers. The exported `send(node)`
callback runs the reviewed request for `node["stepId"]` with `self.client`
and returns its consumed response. For polling it runs the declared
`node["refresh"]` request under the control ID. Keep redirects disabled.
Refreshes count as application samples. The worker uses a separate
connection for `/v3/control`.

## Pre-request authorization and compiled control

For hosted runtime request steps, the generated worker calls `authorize(step, vu, iteration, scenario)` before the reviewed request. Use protocol 2 for standalone plans, or protocol 3 for a reviewed control plan; preserve the generated step fields. The separate bridge connection adds no Locust HTTP sample. Failure stops the test before the request.

The host authorizes each selected request occurrence before sending it; skipped branches issue no authorization or application request. Runtime requests require an explicitly authorized local provider and budget, and cannot be exported to a portable or standalone file.

The [runtime specification](../../specs/ai-runtime.md#authorize-a-request-before-sending-it) defines the one-use grant, exact reply and failure rules, and the restrictions on retries and other request features. Compiled control predicates evaluate fresh evidence without a provider call; mixed plans still require a provider and budget for live decisions. Control acknowledgements and terminal receipts remain mandatory. Never retry a dropped bridge response.
