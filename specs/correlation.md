# Automatic correlation

A booking service returns a new reference on every visit. A later request
must carry that same reference. A recording alone has a fixed value. The
correlation plugins extract the actual value at execution time for each user.

## Decide what to reuse

1. Capture the same sequence twice with different references. Remove sensitive
   material before storing recordings. Keep the order and HTTP statuses intact.
2. Run `miniperf plan api.yaml --correlate visits.json --output review.json`. MiniPerf
   looks for string values in earlier JSON bodies or public ID headers that reappear in a later
   query parameter on the same origin and change across recordings.
3. For an optional AI review, append `--compile-provider local --compile-model local --compile-endpoint http://127.0.0.1:8080/v1` for a compatible server.
   Only candidate metadata goes to the model. Review the field and request
   names first. The model can select existing candidates. It cannot change
   a URL or supply executable code.
4. Review the producer, JSON path or header, consumer and parameter. If the order and
   customer IDs both match, inspect another visit before choosing. Apply only
   the intended mapping with `miniperf compile api.yaml --correlate visits.json --approve-correlation review.json --accept-correlation 1 --output reviewed`.
   Inspect the resulting YAML and lock. Re-run discovery if input files change.
5. Export with `miniperf compile reviewed/api.yaml --executor k6 --output scripts`.
   Substitute `jmeter`, `locust` or `gatling` as needed.

## Run without a model

You can also write the same extraction and query mapping by hand or use the
native modules directly. Run `k6/correlation/build.sh dist` from this repository
to package the module with its README and generator. Each engine has a matching
build script. The generated module needs no AI service, provider key or runtime
bridge. If a separate runtime assertion is present, its own grant still applies.

Use nonempty strings of up to 4,096 UTF-8 bytes from JSON objects of at most
32 KiB. Use plain identifier keys. Missing or invalid data must stop dependent
requests for that iteration. Never use a previous iteration's value as a
fallback. Keep credentials and personal information out of query strings.
The application, proxies and engine logs may record the complete URL.

## Reuse a public response ID

When the server sends `X-Order-Id`, save its value for the next request.
This example also reads a line ID from the same response.

```yaml
# Place these steps in one HTTP scenario.
- request:
    url: https://shop.example/orders
    status: 200
    extract:
      order: {header: X-Order-Id}
      line: '$.lines[0].id'
- request:
    url: https://shop.example/status
    status: 200
    query:  # Both values come from this user's current iteration.
      ref: '${order}'
      item: '${line}'
```

For discovery, include a `responseHeaders` string mapping on the producer in
each recording. Record only the public fields needed by the test. The review
shows `header:x-order-id`. The plugin receives `{"header":"x-order-id"}`.
Use one to three alphanumeric segments between `x-` and `-id`, each beginning
with a letter and containing up to 31 characters. MiniPerf rejects sensitive
names. When calling a plugin directly, validate public names before binding.

Match names case-insensitively. Require exactly one value of 1–4096 visible
ASCII characters without spaces or commas. A header-only rule can read an
empty or non-JSON response. Mixed captures must all succeed before reuse.

## Read a redirect without following it

For a 303 response with `Location: /done?orderId=A%2B%26%3D+%25`, use the
following steps. Only the two authored URLs receive traffic.

```yaml
# Resolve the public query field on the response, then encode it once on reuse.
- request:
    url: https://shop.example/issue
    status: 303
    extract:
      order: {location: orderId}
- request:
    url: https://shop.example/check
    status: 200
    query: {ref: '${order}'}  # Decoded value is "A+&= %"
```

Record a single `responseHeaders.Location` to discover a `location:orderId`
candidate. Accept only public names. Status must be 301, 302, 303, 307 or
308. A relative or same-origin URL can supply the field. Omit credentials,
fragments, backslashes and raw commas. Use up to 128 distinct ASCII identifier
keys and printable query values. Duplicate fields or names, missing values
and invalid encoding stop dependent traffic. The model reviews the selector
name. Replay uses fresh values from each user's own response.

## Reuse response body fields

A form response containing `orderId=A%2B1` and a plain text response containing
`sku=B+1` provide the values `A+1` and `B+1` for the lookup below.

```yaml
# A form decodes percent escapes and treats a bare plus as space.
- request:
    url: https://shop.example/issue
    status: 200
    extract: {order: {form: orderId}}
# A text response preserves literal plus signs and percent characters.
- request:
    url: https://shop.example/catalog
    status: 200
    extract: {book: {text: sku}}
- request:
    url: https://shop.example/check
    status: 200
    query: {ref: '${order}', item: '${book}'}
```

Record `Content-Type` in `responseHeaders` for discovery. Use
`application/x-www-form-urlencoded` for forms or `text/plain` with one
`key=value` pair per line for text. Select one body format per response.
Use exact public identifier names. At most 128 pairs fit in a 32 KiB ASCII
body. Values must be 1–4096 printable ASCII characters after decoding.
An invalid pair, duplicate key ignoring case or ambiguous content type
stops dependent requests. Never send secrets in query strings.

## Read cookies, XML and HTML inputs

Three more public selectors read the response that produced the value.
They are available on k6 and Locust. JMeter and Gatling reject them until
their plugins implement the same rules.

```yaml
- request:
    url: https://shop.example/login
    status: 200
    extract:
      session: {setCookie: sid}         # one Set-Cookie named sid
      order: {xml: /orders/order/@id}   # one element or attribute
      form: {html: formRef}             # one <input name="formRef" value="...">
```

- `setCookie`: exactly one `Set-Cookie` with that name. Visible ASCII value of
  1-4096 characters without `;` or `,`. The cookie jar is not read or changed.
- `xml`: an absolute path of 1-8 unprefixed element names, optionally ending
  in `/@attribute`. The document must be `application/xml` or `text/xml`, at
  most 32 KiB, a single root. Every step must match exactly one element. The
  value is a leaf element's text or an attribute. DOCTYPE, entities other than
  `&amp; &lt; &gt; &quot; &apos;`, CDATA, processing instructions, prefixed
  names, duplicate attributes and mixed content stop the iteration.
- `html`: the `value` of the one `<input>` whose `name` matches. The response
  must be `text/html` and at most 32 KiB. Comments are ignored. A missing,
  duplicate or valueless input stops the iteration.

Values are 1-4096 printable ASCII characters after decoding. Everything
else fails closed.
