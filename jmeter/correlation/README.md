# Per-user JSON, header and redirect correlation for Apache JMeter

Use a JSON string, public response header or redirect query value in a later request's query. Each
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
{"orders":[{"id":"A+B /7"},{"id":"other"}],"region":"west"}
```

1. In a JMeter thread group, set the action after a sampler error to
   **Start Next Thread Loop**. Add an HTTP Request for `/orders/latest`.
2. Under that request, add a Response Assertion for the expected status.
   Then add a **JSR223 Assertion** with language `groovy`, script file
   `correlation.groovy`, caching enabled and the following **Parameters**.

```json
{"orderId":["orders",0,"id"],"area":["region"]}
```

The number `0` selects the first entry in `orders`. This path reads
`$.orders[0].id`. Quoting the index as `"0"` causes the assertion to fail.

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

## Capture an ID from a response header

If the response includes `X-Order-Id: A+B/7`, set the assertion's
**Parameters** to the following mapping. Use the lowercase field name in the
mapping. Response matching ignores case.

```json
{"orderId":{"header":"x-order-id"}}
```

This works even with an empty body. In the next request, set **Path** to
`/orders/details?id=${mp_query_value_orderId}`. JMeter sends
`/orders/details?id=A%2BB%2F7`.

To combine that header with the JSON region from the first example, use
one assertion with these **Parameters**.

```json
{"orderId":{"header":"x-order-id"},"area":["region"]}
```

Both values must pass validation before either becomes available.

## Read an ID from a redirect without following it

Suppose an order submission returns this response.

```http
HTTP/1.1 302 Found
Location: /done?orderId=A%2B%26%3D+%25
```

On the producer's HTTP Request, clear both **Redirect Automatically** and
**Follow Redirects**. Add a Response Assertion for the exact expected code
(301, 302, 303, 307 or 308). Set the JSR223 Assertion's **Parameters** to
the following JSON. The field name `orderId` is case-sensitive.

```json
{"order":{"location":"orderId"}}
```

Set the later HTTP Request's **Path** to `/consume?id=${mp_query_value_order}`.
The assertion decodes `A+&= %` and encodes it once for reuse. The next
request goes to `/consume?id=A%2B%26%3D%20%25`. No request goes to `/done`.

- Supply exactly one `Location` field. Relative paths, query-only targets
  and absolute HTTP(S) URLs on the producer's origin are supported. The
  scheme, hostname and effective port must match. Credentials, network
  paths starting with `//`, fragments, backslashes and raw commas fail.
- The raw value must be 1–4096 visible ASCII characters. Include 1–128
  `name=value` pairs separated by `&`. Names must be literal identifiers
  matching `[A-Za-z_][A-Za-z0-9_]{0,63}`, unique even when ignoring case.
- Every value must decode to 1–4096 printable ASCII characters. A literal
  `+` decodes to a space. Encode a plus as `%2B` and an ampersand as `%26`.
  Malformed escapes or a missing selected field fail the entire assertion,
  including any other header or JSON captures in the same mapping.

## Limits and failure behavior

- Each JSON path has 1–16 segments. Strings select object keys. Output names
  and keys match `[A-Za-z_][A-Za-z0-9_]{0,63}`. Integers select array
  elements by zero-based index from 0 to 65535. Missing entries, mismatched
  container types and expressions fail extraction.
- Header names in the mapping must match `^x-(?:[a-z][a-z0-9]{0,30}-){1,3}id$`.
  The response must have exactly one matching field with 1–4096 visible
  ASCII characters. Spaces, commas, missing fields and duplicates fail the assertion.
- If any rule reads JSON, the body must contain one UTF-8 JSON document up to 32768 bytes, with
  unique object keys. Each selected value must be a nonempty string up to
  4096 UTF-8 bytes.
- Extraction publishes the encoded values only after every rule succeeds.
  On failure the assertion marks the sample failed, reports
  `MiniPerf header correlation failed` or `MiniPerf JSON correlation failed`
  and skips the rest of that iteration.
  Check the JTL for failed samples even when JMeter exits successfully.
- Use only public test values. The assertion omits values from errors, but
  query strings can appear in application access logs and JMeter listeners.
