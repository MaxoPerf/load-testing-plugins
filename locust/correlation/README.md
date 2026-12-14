# Correlate JSON values and response headers in Locust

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

Start this small local service in a separate terminal. It returns an ID with
characters that need URL encoding and checks the decoded query.

```bash
node --input-type=module <<'JS'
import { createServer } from 'node:http';
const id = 'edition + paperback & 2/3';
createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname === '/book') {
    res.writeHead(200, {'Content-Type': 'application/json', 'X-Edition-Id': 'print+2'});
    return res.end(JSON.stringify({ editions: [{ id }] }));
  }
  const ok = url.pathname === '/price' && url.searchParams.get('bookId') === id
    && url.searchParams.get('editionId') === 'print+2';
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
            if response.status_code != 200:
                response.failure("Book lookup failed")
                return
            extract(response, {
                "book": ["editions", 0, "id"],
                "edition": {"header": "x-edition-id"},
            }, variables)
            response.success()

        with self.client.get("/price", name="price", catch_response=True,
                             params=query({"bookId": "book", "editionId": "edition"}, variables),
                             allow_redirects=False, timeout=5) as response:
            if response.status_code != 200:
                response.failure("Price lookup failed")
                return
            response.success()
```

```bash
locust -f locustfile.py --headless -u 2 -r 2 -t 5s --only-summary --host http://127.0.0.1:8787
```

Expect successful samples named `book` and `price`. Change the index from
`0` to `1` in the extraction and rerun. The only edition is at index zero. The book
request fails and Locust skips the price lookup. Stop the service with Ctrl+C.

## Contract

- Call `extract(response, specs, variables)` inside a `catch_response=True`
  block after checking status. Map each variable to a JSON path or a header.
  For a header-only response use
  `extract(response, {"order": {"header": "x-order-id"}}, variables)`.
  The plugin skips body parsing in this case.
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
