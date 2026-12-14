# Reuse response values in Locust

Extract public identifiers from an API response and pass them to the next HTTP
request as encoded query parameters. Each task creates its own variables.
The Python module runs inside Locust without an AI provider or bridge.

## Generate the module

In a clean directory containing `plugin.ts`, use Node.js 22.18 or newer
and a Python virtual environment with Locust 2.47.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install locust==2.47.0
node --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { locustCorrelationPlugin } from './plugin.ts';
writeFileSync('miniperf_correlation.py', locustCorrelationPlugin());
JS
```

## Run a native example

Start this local service in a separate terminal. The book lookup returns a
303 with a public order ID in `Location`, an edition ID in `X-Edition-Id` and
a book ID in JSON. The price endpoint checks all three decoded values.

```bash
node --input-type=module <<'JS'
import { createServer } from 'node:http';
const id = 'edition + paperback & 2/3';
createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname === '/book') {
    res.writeHead(303, {
      'Content-Type': 'application/json',
      'X-Edition-Id': 'print+2',
      Location: '/done?orderId=A%2B%26%3D+%25',
    });
    return res.end(JSON.stringify({ editions: [{ id }] }));
  }
  const ok = url.pathname === '/price' && url.searchParams.get('bookId') === id
    && url.searchParams.get('editionId') === 'print+2'
    && url.searchParams.get('orderId') === 'A+&= %';
  res.writeHead(ok ? 200 : 400).end();
}).listen(8787, '127.0.0.1');
JS
```

Save this as `locustfile.py` next to `miniperf_correlation.py`.

```python
from locust import HttpUser, constant, task
from miniperf_correlation import extract, query


class Reader(HttpUser):
    wait_time = constant(1)

    @task
    def read(self):
        variables = {}
        with self.client.get("/book", name="book", catch_response=True,
                             allow_redirects=False, timeout=5) as response:
            if response.status_code != 303:
                response.failure("Book lookup failed")
                return
            extract(response, {
                "book": ["editions", 0, "id"],
                "edition": {"header": "x-edition-id"},
                "order": {"location": "orderId"},
            }, variables)
            response.success()

        params = query({"bookId": "book", "editionId": "edition", "orderId": "order"}, variables)
        with self.client.get("/price", name="price", catch_response=True, params=params,
                             allow_redirects=False, timeout=5) as response:
            if response.status_code != 200:
                response.failure("Price lookup failed")
                return
            response.success()
```

```bash
locust -f locustfile.py --headless -u 2 -r 2 -t 5s --only-summary --host http://127.0.0.1:8787
```

Expect successful samples named `book` and `price`. Locust never requests
`/done`. The plugin decodes `A%2B%26%3D+%25` to `A+&= %` and Locust encodes
it once for the price query. Change the index from
`0` to `1` in the extraction and rerun. The only edition is at index zero. The book
request fails and Locust skips the price lookup. Stop the service with Ctrl+C.

## Read form or plain text responses

The same task can capture a book ID from a URL-encoded response or a line
of plain text. Try either row in the example above. Replace the server’s
`Content-Type` and `res.end(...)` body, then change the `"book"` rule in
`extract`. Keep the header and redirect rules. Both examples capture the
same book ID, including its spaces, literal plus and ampersand.

| Response Content-Type | JavaScript body passed to `res.end` | Python rule |
| --- | --- | --- |
| `application/x-www-form-urlencoded` | `'bookId=edition+%2B+paperback+%26+2%2F3&sku=red'` | `"book": {"form": "bookId"}` |
| `text/plain` | `'bookId=edition + paperback & 2/3\r\nsku=red\n'` | `"book": {"text": "bookId"}` |

Both selectors require exactly one matching `Content-Type` header. Media
types ignore case and may include parameters such as `; charset=utf-8`.
Missing, repeated or comma-joined headers fail extraction. The body must
contain 1–32,768 ASCII bytes and 1–128 `key=value` pairs. Only the first
equals sign separates each pair. Use literal field names matching
`[A-Za-z_][A-Za-z0-9_]{0,63}`. Selection is case-sensitive. Duplicate keys
in any casing fail extraction. Every resulting value must contain 1–4,096
printable ASCII characters, including spaces.

- **Form** reads URL-encoded data. Separate pairs with `&`. Raw spaces
  and line breaks fail. Use `+` for a space, `%2B` for a plus and `%26`
  for an ampersand. The plugin decodes values once. Malformed escapes
  anywhere in the body fail the capture.
- **Text** reads one pair per line with LF or CRLF endings and an optional
  final newline. Spaces, `+`, `%` and `&` are literal. Empty lines and
  lone carriage returns fail extraction.

## Contract

- Call `extract(response, specs, variables)` inside a `catch_response=True`
  block after checking status. Each variable selects a JSON path, form field,
  plain text field, response header or query field from `Location`.
  For a header-only response use
  `extract(response, {"order": {"header": "x-order-id"}}, variables)`.
  The plugin skips body parsing in this case.
- To capture a public redirect parameter, use `{"location": "orderId"}`.
  Check the expected 301, 302, 303, 307 or 308 status and keep
  `allow_redirects=False`. A redirect-only capture skips JSON parsing.
  Accept exactly one `Location` field of 1–4,096 visible ASCII characters
  without spaces, commas, fragments or backslashes. Use a relative target
  such as `?orderId=42` or an absolute HTTP(S) URL with the same scheme,
  hostname and effective port. Credentials and `//host` targets fail.
- The redirect query must have 1–128 `key=value` pairs separated by `&`.
  Keys are literal identifiers matching `[A-Za-z_][A-Za-z0-9_]{0,63}`.
  Selection is case-sensitive. Duplicate keys, even with different casing,
  fail the entire capture. Every value must decode to 1–4,096 printable
  ASCII characters. Use `+` for a space and `%2B` for a literal plus.
- Use a lowercase header name matching `^x-(?:[a-z][a-z0-9]{0,30}-){1,3}id$`.
  The response must have exactly one matching field, ignoring case. Use
  1–4,096 visible ASCII characters with no spaces or commas. Missing, repeated
  and comma-joined values fail extraction.
- JSON paths have 1–16 segments.
  Use string keys for objects and zero-based integers from 0 to 65535 for
  arrays. For example, `["orders", 0, "id"]` reads `$.orders[0].id`.
  Missing keys, out-of-range indexes and mismatched types fail extraction.
  The response must be UTF-8 JSON up to 32 KiB with unique object keys.
  Each result must be a string of 1–4096 UTF-8 bytes.
- Extraction commits all requested values together. Use a new variable name
  for each capture. Failure clears the task’s bindings, records a generic
  request error and raises Locust's `RescheduleTask`. Let Locust handle it.
- `query(mapping, variables)` maps parameter names to previously extracted
  variables. It raises a generic error before the request if a binding is
  missing or invalid. Pass the returned dictionary to `HttpUser` as `params`
  for a single round of encoding.
- Keep variables local to each task and use a trusted destination on the same
  origin. URLs can appear in access logs. Use public values only and give
  requests stable names to keep dynamic values out of the stats table.
