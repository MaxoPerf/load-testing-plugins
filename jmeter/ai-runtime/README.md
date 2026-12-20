# AI runtime assertions and decisions for Apache JMeter

Attach a Groovy JSR223 Assertion to an HTTP sampler to ask a local MiniPerf
runtime bridge to evaluate the response. For example, check that an order
confirmation names the item the customer bought. The bridge owns that
instruction, the provider credentials and the call budget. JMeter receives
only the step ID and a short-lived connection grant.

Tested with JMeter 5.6.3 and Java 21. The assertion uses the JDK HTTP client,
Groovy and Jackson bundled with this setup. Run the bridge in the same network
namespace as the JMeter process. Each distributed worker needs its own bridge.

## Use in a native test plan

From the repository root, generate a script for the step `order.confirm`
with a five-second timeout. This example uses Node.js 22.22 to run the
TypeScript generator. Only the generated Groovy file is needed by JMeter.

```bash
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { jmeterRuntimePlugin } from './jmeter/ai-runtime/plugin.ts';

writeFileSync('runtime.groovy', jmeterRuntimePlugin(['order.confirm'], 5000));
JS
```

1. In JMeter, create a thread group named `Checkout` and add your HTTP Request
   sampler. Add a Response Assertion for the expected status first.
2. Add a **JSR223 Assertion** under the same sampler. Select `groovy`, set
   **Script file** to `runtime.groovy`, set **Parameters** to `order.confirm`,
   enable script caching and leave the inline script empty. Save as `checkout.jmx`.
   The equivalent entry inside the sampler's child `hashTree` is shown below.

```xml
<JSR223Assertion guiclass="TestBeanGUI" testclass="JSR223Assertion" testname="Confirm ordered item">
  <stringProp name="scriptLanguage">groovy</stringProp>
  <stringProp name="filename">runtime.groovy</stringProp>
  <stringProp name="parameters">order.confirm</stringProp>
  <stringProp name="cacheKey">true</stringProp>
</JSR223Assertion>
<hashTree/>
```

3. Configure the bridge to authorize the pair `Checkout` and `order.confirm`
   with your instruction and budget. Have the bridge launcher supply
   `MINIPERF_RUNTIME_PORT` and `MINIPERF_RUNTIME_TOKEN` in the worker environment.
   Keep the token out of the JMX file, command line and logs. Run from the
   directory containing both files.

```bash
: "${MINIPERF_RUNTIME_PORT:?Start the local runtime bridge first}"
: "${MINIPERF_RUNTIME_TOKEN:?A worker grant is required}"
jmeter -n -t checkout.jmx -l checkout.jtl -j checkout.log \
  -Jjmeter.save.saveservice.assertion_results_failure_message=true
```

Inspect the sampler's `success` and `failureMessage` columns in the JTL.
JMeter can exit successfully even when assertions fail. A negative verdict
fails the sample and skips to the next thread iteration. An earlier failed
assertion skips the AI call. A missing grant, unsafe input, timeout or
invalid verdict fails the sample and stops that thread. Waiting for the
verdict occupies the thread and can affect throughput, but the control
request creates no additional JMeter sample.

## Bridge contract and limits

Each assertion uses one of the distinct IDs supplied to
`jmeterRuntimePlugin(stepIds, timeoutMs)`. IDs match
`^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$`. Use a different ID for each check in a
thread iteration. The timeout is an integer from 1 to 120000 milliseconds.

The launcher selects the bridge protocol through `MINIPERF_RUNTIME_PROTOCOL`.
The worker sends one authenticated JSON POST to `http://127.0.0.1:<port>`
using the path below.

| Environment value | Path | Verdict check |
| --- | --- | --- |
| Unset or `1` | `/evaluate` | The worker checks the HTTP status and verdict body. |
| `2` | `/v2/evaluate` | The bridge must also echo the exact `X-MiniPerf-Attempt` header once. |

For version 2 the assertion generates a fresh, cryptographically random
32-character lowercase hexadecimal value for each observation. Keep this
header out of logs. A missing, repeated or mismatched echo fails the sample
and stops the thread. An empty or unknown protocol value fails before the
bridge call. The worker never retries with a different protocol.

Both versions use the same request body. The thread group supplies the
scenario name. Thread numbers start at one and each thread's iteration
counter starts at zero.

```json
{"stepId":"order.confirm","vu":1,"iteration":0,"scenario":"Checkout","status":201,"body":"Order confirmed for one book"}
```

The bridge must return HTTP 200 and exactly `{"outcome":"pass"}` or
`{"outcome":"fail"}` within 256 bytes. Redirects are disabled.

The worker accepts UTF-8 response bodies up to 32768 bytes. If a content
type is present, use `text/plain`, `application/json` or an application type
ending in `+json`. Serialized requests cannot exceed 131072 bytes.
Application headers stay on the worker. The assertion checks for echoed
credentials, but the response body itself is shared with the bridge. Use
test data approved for the configured provider.

## Select a branch with version 3

Use the JMX and sibling `runtime.groovy` from the same MiniPerf export. The
launcher sets `MINIPERF_RUNTIME_PROTOCOL=3`, the loopback port and the
short-lived token. The setup thread must negotiate `aiControlV1` before
JMeter sends any application requests. Keep each worker on its own grant.

To generate the control worker alone, enable the fourth argument. The empty
list means this example has no separate runtime assertions.

```bash
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { jmeterRuntimePlugin } from './jmeter/ai-runtime/plugin.ts';

writeFileSync('runtime.groovy', jmeterRuntimePlugin([], 5000, {}, true));
JS
```

For example, a plan can ask whether an order is ready and issue one of two
requests. The bridge holds the question and validates the reviewed path.
Use Groovy JSR223 Samplers with script caching and `runtime.groovy` for the
following commands. Put the JSON in **Parameters**.

| Position | Parameters |
| --- | --- |
| Once in a setup thread group | `{"op":"handshake"}` |
| Immediately before the order HTTP sampler | `{"op":"guard"}` |
| After the order HTTP sampler | `{"op":"start","index":0,"kind":"if","id":"ready","path":"steps[1]","offset":0,"stride":1,"slots":["then","else"]}` |
| After both If Controllers | `{"op":"terminal","index":0}` |

Use the If Controller expression `${__groovy(vars.get('mp_control_0') == 'then')}`
for the receipt request and replace `then` with `else` for the pending request.
Put a guard before each HTTP sampler and use `${mp_timeout}` for both HTTP
timeouts. Disable redirects. The guard checks the enclosing deadline.
Set the thread group's action on sampler error to **Stop Thread**. Add a
final JSR223 Assertion with the same script and `{"op":"verify"}` under each
HTTP sampler so a failed sample closes its active visit.

The worker sends bounded evidence to `/v3/control`. It waits for the host to
acknowledge the typed decision before selecting a branch. A missing receipt,
an unknown label or a string in place of a boolean stops the thread. Check
the bridge receipts and JMeter log for failures. Control samplers stay out of
the JTL. A wait or loop refresh is a measured HTTP sampler. User, iteration,
loop index and observation attempt all start at one for version 3.

## Test and build

With Bash and Docker, run these commands from the repository root.

```bash
scripts/test.sh jmeter/ai-runtime
jmeter/ai-runtime/build.sh ./dist
```

## Pre-request authorization and compiled control

For hosted runtime request steps, the generated JMX uses a JSR223 authorization sampler before the reviewed HTTP sampler. Use protocol 2 for standalone plans, or protocol 3 for a reviewed control plan; keep the generated request fields and ordering together. The authorization sampler is ignored in the JTL; failure stops the thread before the request. Inspect the JTL and log as well as the process exit status.

The host authorizes each selected request occurrence before sending it; skipped branches issue no authorization or application request. Runtime requests require an explicitly authorized local provider and budget, and cannot be exported to a portable or standalone file.

The [runtime specification](../../specs/ai-runtime.md#authorize-a-request-before-sending-it) defines the one-use grant, exact reply and failure rules, and the restrictions on retries and other request features. Compiled control predicates evaluate fresh evidence without a provider call; mixed plans still require a provider and budget for live decisions. Control acknowledgements and terminal receipts remain mandatory. Never retry a dropped bridge response.
