# Reuse response values in k6

A catalog returns a book ID in JSON, an edition ID in the `X-Edition-Id` header and an order ID in a redirect URL. Use `createCorrelation()` to capture all three and send them to a details endpoint without following the redirect. Each virtual user starts each iteration with an empty set of values. This JavaScript module works with stock k6 and runs without an evaluator, credentials or a model.

## Run a loopback example

Use a fresh directory containing a copy of `plugin.ts`. Install k6 on your PATH and use Node.js 22.12 or later to generate the module and serve the fixture. The example runs two virtual users with two iterations each.

Save the native k6 script as `main.js`.

```js
import { check, fail } from 'k6';
import { createCorrelation } from './correlation.js';

export const options = {
  scenarios: {
    books: { executor: 'per-vu-iterations', vus: 2, iterations: 2 },
  },
  thresholds: { checks: ['rate==1'] },
};

export default function () {
  const values = createCorrelation();
  const catalog = values.request('GET', __ENV.ORIGIN + '/catalog', null, {
    tags: { name: 'catalog' },
    responseType: 'text',
  });
  if (!check(catalog, { 'catalog redirect': r => r.status === 302 })) {
    fail('Catalog unavailable');
  }

  values.extract(catalog, {
    item: ['books', 0, 'id'],
    edition: { header: 'x-edition-id' },
    order: { location: 'orderId' },
  });
  const details = values.request('POST', __ENV.ORIGIN + '/details?format=json',
    { bookId: 'item', editionId: 'edition', orderId: 'order' },
    { tags: { name: 'details' }, headers: { 'Content-Type': 'application/json' } },
    JSON.stringify({ quantity: 2 }));
  if (!check(details, { 'book found': r => r.status === 200 })) {
    fail('Book lookup failed');
  }
}
```

Save the fixture and launcher as `run.mjs`. The book ID contains spaces, an ampersand and a plus sign. The server checks both IDs from the headers, the book ID, the existing `format` parameter and the JSON request body.

```js
import { execFile } from 'node:child_process';
import { once } from 'node:events';
import { writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { promisify } from 'node:util';
import { k6CorrelationPlugin } from './plugin.ts';

await writeFile('correlation.js', k6CorrelationPlugin());
let issued = 0;
const pending = new Set();
const server = createServer(async (req, res) => {
  const { pathname, searchParams } = new URL(req.url, 'http://127.0.0.1');
  if (pathname === '/catalog') {
    const id = 'Forest & Sky +' + (++issued);
    pending.add(id);
    res.writeHead(302, {
      'Content-Type': 'application/json',
      'X-Edition-Id': 'print+2',
      Location: '/done?orderId=A%2B%26%3D+%25',
    });
    return res.end(JSON.stringify({ books: [{ id }] }));
  }
  let body = '';
  for await (const chunk of req) body += chunk;
  const found = req.method === 'POST' && req.headers['content-type'] === 'application/json'
    && body === JSON.stringify({ quantity: 2 }) && pathname === '/details' && searchParams.get('format') === 'json'
    && searchParams.get('orderId') === 'A+&= %'
    && searchParams.get('editionId') === 'print+2' && pending.delete(searchParams.get('bookId'));
  res.writeHead(found ? 200 : 404).end();
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
try {
  const { stdout } = await promisify(execFile)('k6', ['run', '--no-usage-report', 'main.js'], {
    env: { PATH: process.env.PATH, ORIGIN: 'http://127.0.0.1:' + server.address().port },
  });
  console.log(stdout);
  console.log({ issued, unused: pending.size });
} finally {
  server.close();
}
```

Run the launcher from that directory.

```bash
node --experimental-strip-types run.mjs
```

Expect eight application requests, four IDs issued and zero unused. Add `&ORDERID=second` to the fixture’s `Location` value to see extraction fail before the details request. The failed check ends the iteration and the threshold makes k6 exit nonzero.

## Read a form or plain-text response

Try either variation with the same loopback example. Keep `responseType: 'text'`, the redirect status check, both header selectors and the details request. Replace the `item` line in `main.js` and the response’s `Content-Type` and `res.end` in `run.mjs` as shown below. Run the launcher again and expect the same four successful lookups.

### URL-encoded form

Use `item: { form: 'bookId' },` and set `Content-Type` to `application/x-www-form-urlencoded`. Return the form fields as the response body.

```js
return res.end('bookId=' + encodeURIComponent(id) + '&sku=red');
```

The helper splits on `&`, converts `+` to a space and decodes percent escapes once. Use `%2B` for a literal plus and `%26` for a literal ampersand. The raw body must contain only visible ASCII without spaces.

### Plain text

Use `item: { text: 'bookId' },` and set `Content-Type` to `text/plain; charset=UTF-8`. Return one field per line.

```js
return res.end('bookId=' + id + '\r\nsku=red\n');
```

Separate lines with LF or CRLF and optionally end with one newline. Spaces, plus signs, percent signs and ampersands are literal. Blank lines and stray carriage returns fail extraction.

Both formats require one matching `Content-Type` header and 1–32,768 ASCII bytes. Use 1–128 `name=value` fields with names matching `[A-Za-z_][A-Za-z0-9_]{0,63}`. The first `=` separates the name and value. Match names exactly and keep them unique ignoring case. Every value must contain 1–4,096 printable ASCII characters after decoding. Try replacing `sku=red` with `sku=` to see an unselected field fail the entire capture.

## Use the helper in a test

- Map each variable in `values.extract(response, rules)` to a JSON path, a form field, a text field, a response header or a query field in `Location`. For a header-only response use `values.extract(response, { order: { header: 'x-order-id' } })`. The plugin skips body parsing in this case.
- Use a lowercase header name matching `^x-(?:[a-z][a-z0-9]{0,30}-){1,3}id$`. The response must have exactly one matching field, ignoring case. Use 1–4,096 visible ASCII characters with no spaces or commas. Missing, repeated and comma-joined values fail the check.
- Check the exact redirect status (301, 302, 303, 307 or 308) before calling `values.extract(response, { order: { location: 'orderId' } })`. The selector is case-sensitive. Supply a single `Location` header of 1–4,096 visible ASCII characters without spaces, commas, fragments or backslashes. Use a relative reference or an absolute HTTP(S) URL on the original origin. Network paths starting with `//` and credentials are rejected.
- Use 1–128 `name=value` pairs separated by `&`. Names must match `[A-Za-z_][A-Za-z0-9_]{0,63}` and be unique ignoring case. The helper decodes each value once, converting `+` to a space and `%2B` to a literal plus sign. All values must decode to nonempty printable ASCII, even those you do not select.
- JSON paths have 1–16 segments. Use case-sensitive strings for JSON object keys and zero-based integers from 0 to 65,535 for array indices. For example, MiniPerf YAML `$.orders[0].id` becomes `['orders', 0, 'id']` in k6. A string such as `'0'` only matches an object key. A missing index or a type mismatch fails the check. Use a complete JSON text response up to 32 KiB. Each selected value must be a nonempty string of at most 4,096 UTF-8 bytes. The helper publishes all values together after every rule succeeds. Use a new variable name for each capture. Extraction failure clears the iteration’s bindings and ends the iteration.
- `values.request(method, url, query, params, body)` accepts an optional final body argument. Omit it for a bodyless request. For JSON, pass `JSON.stringify({quantity: 2})` and set `params.headers` to `{"Content-Type": "application/json"}`. Give it a stable `params.tags.name`. Pass `null` for no query bindings, or map new query parameter names to previously captured variables. Use an absolute URL on the same origin. The helper encodes each value once and disables redirects.
- Keep HTTP debugging and host overrides off. Use public identifiers only. Query parameters may appear in server and proxy logs. Keep the checks threshold enabled so failed bindings fail the run.
