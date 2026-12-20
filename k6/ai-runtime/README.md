# MiniPerf runtime assertions and decisions for k6

Use a normal k6 HTTP request to collect a response. Then call `evaluate` to check a condition that needs a fresh decision, such as whether an order message promises delivery. The virtual user waits for the verdict before continuing. The MiniPerf bridge owns the reviewed instructions, provider credentials and decision budget.

`plugin.ts` generates a JavaScript module for stock k6. It uses only built-in k6 modules. Generate it once for the assertion IDs in your test and put it next to the k6 script.

## Run a local example

Use a fresh directory containing a copy of `plugin.ts`. You need Node.js 22.12 or later, k6 on your PATH and a local installation of `@maxoperf/miniperf` that exports `startApiRuntimeBridge`. This example uses a loopback order endpoint and a deterministic evaluator. It sends no evidence to a model service.

Save this as `main.js`. Keep the runtime thresholds when adding your own checks.

```js
import http from 'k6/http';
import { check, fail } from 'k6';
import { evaluate, runtimeThresholds } from './runtime.js';

export const options = {
  scenarios: {
    checkout: { executor: 'per-vu-iterations', vus: 2, iterations: 2 },
  },
  thresholds: { checks: ['rate==1'], ...runtimeThresholds },
};

export default function () {
  const order = http.get(__ENV.ORDER_URL, {
    redirects: 0,
    responseType: 'text',
    tags: { name: 'order' },
  });
  if (!check(order, { 'order accepted': r => r.status === 202 })) {
    fail('Unexpected order status');
  }
  evaluate('delivery', order);
}
```

Save the launcher as `run.mjs`. It generates `runtime.js`, grants one assertion for each of four visits and passes a temporary bridge token to the k6 process.

```js
import { execFile } from 'node:child_process';
import { once } from 'node:events';
import { writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { promisify } from 'node:util';
import { startApiRuntimeBridge } from '@maxoperf/miniperf';
import { k6RuntimePlugin } from './plugin.ts';

await writeFile('runtime.js', k6RuntimePlugin(['delivery'], 5000));
const server = createServer((req, res) => {
  res.writeHead(202, { 'Content-Type': 'application/json' });
  res.end('{"state":"scheduled"}');
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
let bridge;
try {
  bridge = await startApiRuntimeBridge({
    steps: [{ scenario: 'checkout', stepId: 'delivery', instruction: 'Is delivery scheduled?' }],
    signal: AbortSignal.timeout(30000),
    allowRuntime: true,
    parallelism: 2,
    maxCalls: 4,
    maxCallsPerUser: 2,
    provider: {
      async decideApi(instruction, evidence) {
        const { state } = JSON.parse(evidence.response.body);
        return {
          schemaVersion: 2, kind: 'assertion', observationId: evidence.observationId,
          outcome: state === 'scheduled' ? 'pass' : 'fail',
        };
      },
    },
    onReceipt: r => console.log(r.vu, r.iteration, r.outcome),
  });
  const result = await promisify(execFile)('k6', ['run', '--no-usage-report', 'main.js'], {
    env: {
      PATH: process.env.PATH,
      ORDER_URL: 'http://127.0.0.1:' + server.address().port + '/order',
      ...bridge.environment,
    },
  });
  console.log(result.stdout);
} finally {
  server.close();
  await bridge?.close();
}
```

Run the launcher from that directory.

```bash
node --experimental-strip-types run.mjs
```

Expect four `passed` receipts. Change the fixture's response state to `pending` to see the HTTP checks pass and the delivery checks fail. A negative decision ends the current iteration and the threshold makes k6 exit nonzero. An invalid verdict, timeout or unavailable bridge aborts the run.

## Configure an existing script

- `k6RuntimePlugin(stepIds, timeoutMs)` accepts distinct IDs and an integer bridge deadline from 1 to 120000 ms. Use a bridge deadline long enough for the evaluator and local transport.
- `evaluate(stepId, response)` uses the k6 virtual user ID, scenario name and scenario-wide iteration number. Use `evaluate(stepId, response, iteration, scenario)` to provide a per-user iteration number and the original scenario name when they differ from k6's values.
- Keep the launcher and k6 in the same network namespace. The plugin posts to `127.0.0.1` using `MINIPERF_RUNTIME_PORT` and `MINIPERF_RUNTIME_TOKEN`. Pass them only to the worker. Keep HTTP debugging, host overrides and `--no-thresholds` disabled.
- Pass the entire `bridge.environment` to k6 as shown above. When `MINIPERF_RUNTIME_PROTOCOL` is absent or `1`, the worker posts to `/evaluate`. With `2`, it posts to `/v2/evaluate` and sends a fresh cryptographically random 32-character lowercase hexadecimal `X-MiniPerf-Attempt` header for each observation. The bridge must echo that value exactly once and return the same single-field verdict, such as `{"outcome":"pass"}`. Missing, duplicate or mismatched echoes abort the run. Empty and unknown protocol versions also abort. There is no fallback. Keep attempt values out of logs.
- Use a complete UTF-8 response body of at most 32 KiB. Supported media types are `text/plain`, `application/json` and `application/*+json`. A missing content type is allowed. Only share approved evidence. Header and cookie checks cannot identify every sensitive value.
- The bridge call carries `miniperf_internal=runtime` and `name=__miniperf_runtime`. MiniPerf excludes it from application samples. For native k6 timing thresholds, select the application tag, for example `http_req_duration{name:order}`.

## Choose a branch with version 3

Use the exported `main.js` and `runtime.js` together with a host that grants
`aiControlV1`. The launcher supplies the port, token and
`MINIPERF_RUNTIME_PROTOCOL=3`. The assertion launcher above supports the
earlier protocols. A version 3 script checks the grant before sending the
first application request.

To generate the control module alone, copy `plugin.ts` to a new directory
and run the following command. The empty list means no separate assertions.

```bash
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { k6RuntimePlugin } from './plugin.ts';
writeFileSync('runtime.js', k6RuntimePlugin([], 5000, true));
JS
```

For example, the following control tree asks the host about the order
response. The host holds the question for `ready`. A boolean false selects
`pending`. A string or missing acknowledgement stops execution.

```js
import { runControls, runtimeThresholds } from './runtime.js';

export const options = { thresholds: runtimeThresholds };
const request = stepId => ({ kind: 'request', stepId });
const control = [
  request('order'),
  { kind: 'if', id: 'ready', path: 'steps[1]',
    children: { then: [request('receipt')], else: [request('pending')] } },
];
```

Inside the default function call
`runControls(control, user, iteration, send)` once per iteration. Use
one-based user and per-user iteration numbers. The exported `send(node,
deadline)` callback runs the reviewed HTTP step for `node.stepId` and
returns its response. For polling, it runs the declared `node.refresh`
request under the control ID. Disable redirects and cap the HTTP timeout
by the remaining milliseconds until the absolute deadline. Refreshes count
as application samples. The worker tags calls to `/v3/control` as internal.

## Build and test

From the repository root, use Bash and Docker.

```bash
scripts/test.sh k6/ai-runtime
k6/ai-runtime/build.sh out
```

## Pre-request authorization and compiled control

For hosted runtime request steps, the generated worker calls `authorize(step, iteration, scenario)` before sending the reviewed HTTP request. Use protocol 2 for standalone plans, or protocol 3 for a reviewed control plan; preserve the generated step fields; the bridge grants only that single request. The bridge call and its check carry `miniperf_internal=runtime`; exclude that tag from application metrics. A failed authorization aborts the test before the request.

The host authorizes each selected request occurrence before sending it; skipped branches issue no authorization or application request. Runtime requests require an explicitly authorized local provider and budget, and cannot be exported to a portable or standalone file.

The [runtime specification](../../specs/ai-runtime.md#authorize-a-request-before-sending-it) defines the one-use grant, exact reply and failure rules, and the restrictions on retries and other request features. Compiled control predicates evaluate fresh evidence without a provider call; mixed plans still require a provider and budget for live decisions. Control acknowledgements and terminal receipts remain mandatory. Never retry a dropped bridge response.
