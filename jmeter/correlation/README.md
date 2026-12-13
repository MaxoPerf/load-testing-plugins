# Per-user JSON correlation for Apache JMeter

Use a JSON string from one HTTP response in a later request's query. Each
thread owns its values. The first extraction in each thread iteration clears
that thread's previous outputs. The Groovy assertion works without a model,
API key or runtime bridge.

Tested with JMeter 5.6.3 and Java 21. JMeter supplies Groovy and Jackson.
From the repository root, generate the assertion using Node.js 22.22.

```bash
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { jmeterCorrelationPlugin } from './jmeter/correlation/plugin.ts';

writeFileSync('correlation.groovy', jmeterCorrelationPlugin());
JS
```

## Use in a native test plan

Suppose `GET /orders/latest` returns the following response.

```json
{"order":{"id":"A+B /7"},"region":"west"}
```

1. In a JMeter thread group, set the action after a sampler error to
   **Start Next Thread Loop**. Add an HTTP Request for `/orders/latest`.
2. Under that request, add a Response Assertion for the expected status.
   Then add a **JSR223 Assertion** with language `groovy`, script file
   `correlation.groovy`, caching enabled and the following **Parameters**.

```json
{"orderId":["order","id"],"area":["region"]}
```

3. In a later HTTP Request in the same thread group and iteration, use this
   **Path** on the same origin. Leave the query out of the Parameters table
   so JMeter does not encode the values twice.

```text
/orders/details?id=${mp_query_value_orderId}&region=${mp_query_value_area}
```

The example sends `/orders/details?id=A%2BB%20%2F7&region=west`. Define each
variable once per iteration. Keep every producer before its consumers,
outside any conditional branch that could bypass extraction.

4. Save the plan as `orders.jmx`. Run from the directory containing both files.

```bash
jmeter -n -t orders.jmx -l orders.jtl -j orders.log \
  -Jjmeter.save.saveservice.url=false \
  -Jjmeter.save.saveservice.response_data=false \
  -Jjmeter.save.saveservice.response_data.on_error=false
```

## Limits and failure behavior

- Parameters map output names to arrays of 1–16 nested JSON object keys.
  Names and keys match `[A-Za-z_][A-Za-z0-9_]{0,63}`. Array indexes and
  expressions are unsupported.
- The response must contain one UTF-8 JSON document up to 32768 bytes, with
  unique object keys. Each selected value must be a nonempty string up to
  4096 UTF-8 bytes.
- Extraction publishes the encoded values only after every path succeeds.
  On failure the assertion marks the sample failed, reports
  `MiniPerf JSON correlation failed` and skips the rest of that iteration.
  Check the JTL for failed samples even when JMeter exits successfully.
- Use only public test values. The assertion omits values from errors, but
  query strings can appear in application access logs and JMeter listeners.
