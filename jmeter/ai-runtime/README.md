# AI runtime assertions for Apache JMeter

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

## Test and build

With Bash and Docker, run these commands from the repository root.

```bash
scripts/test.sh jmeter/ai-runtime
jmeter/ai-runtime/build.sh ./dist
```
