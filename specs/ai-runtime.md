# Runtime assertions and flow control

A plugin can check an assertion or ask a question that selects an authored branch. It can use
MiniPerf or any compatible local host. The plugin never chooses a model.
A site can run its own provider and keep evidence on its own network.

## Build a module

From a repository checkout run `k6/ai-runtime/build.sh dist` with Docker
and Bash. Substitute `jmeter`, `locust` or `gatling` for another engine.
Extract the tarball into a new directory. It contains a native source
example for step ID `delivery` with a 10-second bridge deadline. To use
other IDs, regenerate from `plugin.ts` following the included README.
Node.js is needed only for generation or a JavaScript host.

## Host contract

Use one host per trusted worker. Bind only to IPv4 loopback on a fresh
port. Pass the decimal port as `MINIPERF_RUNTIME_PORT` and a fresh random
32-byte base64url token without padding as `MINIPERF_RUNTIME_TOKEN` to
the worker process alone. Never forward provider credentials. Treat the
test script and plugins as trusted code with access to this grant.

### Select a protocol

Pass the host’s bridge environment to the worker unchanged. For a custom
host, select one protocol for the lifetime of the grant. The host must
accept only the endpoints listed for that protocol.

| `MINIPERF_RUNTIME_PROTOCOL` | Request | Attempt header |
| --- | --- | --- |
| Unset or exactly `1` | `POST /evaluate` | None. Existing hosts and workers keep their original contract. |
| Exactly `2` | `POST /v2/evaluate` for assertions; `POST /v2/authorize` for reviewed pre-request authorization | Required on the request and echoed once on a successful HTTP response. |
| Exactly `3` | `POST /v3/control` for decisions, `POST /v2/evaluate` for reviewed assertions, and `POST /v2/authorize` for reviewed requests | Version 2 attempt header and echo rules apply to assertions; occurrence tracking follows the reviewed traversal. Decision frames carry visit and observation IDs. |

An empty string or any other value is invalid. Fail the check without
dispatching an evaluation. Never probe another endpoint, retry with a
different protocol or downgrade after an error.

### Request and verdict

Assertion requests require `Authorization: Bearer <token>` and
`Content-Type: application/json`. The JSON payload is identical.

```json
{"scenario":"checkout","stepId":"delivery","vu":1,"iteration":0,"status":202,"body":"{\"state\":\"scheduled\"}"}
```

The VU identifier is positive. Iterations start at zero. The body is a
UTF-8 string of at most 32 KiB. Only use approved endpoints and response
data. Keep instructions on the host keyed by scenario and step ID. Reject
unknown IDs and exhausted grants. For versions 1 and 2, also reject duplicate
user/iteration/step combinations within a scenario. Bound concurrency and deadlines. Sanitize evidence
before provider dispatch. Never log tokens or raw observations.

Return HTTP 200 and a JSON object with just `{"outcome":"pass"}` or
`{"outcome":"fail"}`. Use a non-2xx error for invalid requests, missing
grants, timeouts and provider errors. A missing verdict fails the check.
Never repeat the original HTTP request to recover a missing decision.
Close the listener and discard the grant when the worker exits.

### Bind each version 2 verdict to its observation

1. The worker draws 16 fresh bytes from a cryptographically secure random
   source for each observation. Encode them as exactly 32 lowercase hex
   characters and send a single `X-MiniPerf-Attempt` request header.
2. The host checks the bearer grant, observation identity and header.
   Reject missing, malformed, duplicate or previously used attempts.
   Reserve the attempt and the scenario, step, VU and iteration together
   before invoking the provider. In version 2 a new attempt cannot authorize a
   repeated identity. An attempt cannot be reused for a different identity.
3. For either a pass or a fail, the host returns HTTP 200 with exactly one
   `X-MiniPerf-Attempt` response header containing the original value.
   Keep the single-field verdict JSON unchanged.
4. Before accepting a verdict the worker checks the header name without
   regard to case and compares the value exactly. Missing, mismatched,
   repeated or comma-joined echoes fail the check, even if the body says
   `pass`.

For version 3 assertions, reserve each fresh attempt and validate the next
occurrence in the approved traversal instead of requiring a unique identity tuple.
For example, an assertion `stock` inside a two-pass `until` can appear twice
with the same scenario, step, VU and iteration; both occurrences require distinct
attempts and must occur in the reviewed order. If both observations see the
same HTTP response, both requests can carry this body:

```json
{"scenario":"checkout","stepId":"stock","vu":1,"iteration":0,"status":200,"body":"in stock"}
```

| Reviewed occurrence | Example `X-MiniPerf-Attempt` | Host action |
| --- | --- | --- |
| First pass | `07fb05126f90485ebcedbdcf263344a4` | Evaluate and echo this attempt. |
| Second pass | `84711919c26d49398e94191729678dae` | Evaluate again and echo the new attempt. |
| After loop exit | Any fresh attempt | Reject the unreviewed occurrence. |

Reusing the first attempt on the second pass also fails.

The attempt identifies one exchange. It grants no permissions and belongs
only in the bridge headers. Never include it in application requests,
provider prompts, verdict bodies, logs, metrics or diagnostics. Discard
the host’s set of used attempts when the grant ends.


## Authorize a request before sending it

A reviewed runtime request requires a host with explicit local provider authorization.
A standalone request uses protocol 2. A request in a reviewed control plan uses
protocol 3 for control frames and the same `/v2/authorize` exchange for each
selected request occurrence, in the approved traversal order. Before sending the application request, the worker
posts to `/v2/authorize` using the bearer token and JSON content type. The
instruction stays on the host. A fresh cryptographically random 16-byte
attempt, encoded as 32 lowercase hexadecimal characters, goes in the single
`X-MiniPerf-Attempt` header. The body contains exactly these fields:

```json
{"stepId":"order","scenario":"checkout","vu":1,"iteration":0,"method":"GET","url":"https://example.com/orders/42","status":200,"followRedirects":false}
```

The host binds the instruction and grant to the reviewed step, scenario,
user, iteration, method, URL, expected numeric status and disabled redirects.
It reserves the attempt before invoking the provider. Protocol 2 also reserves
the identity; protocol 3 validates the next reviewed occurrence, allowing a
fresh attempt for a later occurrence in a loop. A provider
receives the reviewed instruction and request metadata and must return the
matching typed request decision; it cannot substitute a different destination
or method. The provider interface is `decideRequest(instruction, observation, signal)`:
the observation has `schemaVersion: 2`, an `observationId`, `mode: "request"`
and `request` containing `method`, `url`, `status` and `followRedirects: false`.
Its reply must contain exactly `schemaVersion: 2`, the same `observationId`,
`kind: "request"`, and the same four request fields. Only HTTP 200, exactly one
matching attempt echo and the single-field
JSON object `{"outcome":"authorized"}` allow the worker to send that one
reviewed application request. The authorization is not reusable. Unknown or
replayed identities, denial, malformed or mismatched replies, missing or repeated
echoes, redirects, timeouts and transport errors stop execution before that
request. A dropped response is uncertain and is not retried; neither the
bridge exchange nor the application request is replayed to recover it.

Runtime request plans can include reviewed control branches. The host authorizes
only the selected occurrence; skipped branches send no authorization or application
request. Plans containing runtime requests cannot also contain conditional requests,
retries, uploads or cleanup. They require an unpartitioned local run with an
explicitly authorized provider and budget, and are unavailable in free or managed
execution and portable or file export. The native host limits runtime timeouts to
20 seconds, request headers to 4096 bytes and HTTP control request bodies to
256 KiB. Concurrency, queue and reviewed decision budgets also bound the run. The application request itself must not follow
redirects. Authorization is a separate live decision and consumes its budget;
its metadata and credentials must not appear in application traffic or logs.

## Compiled control decisions

A reviewed deterministic predicate can evaluate fresh evidence locally without
provider credentials or a provider call for that node. The host binds the
predicate to the reviewed path and evaluates the current observation, rather
than storing a fixed answer. Incomplete or invalid evidence fails closed. A
mixed plan still needs a provider and budget for its live nodes; compiled nodes
consume no live decision calls. Control handshake, acknowledgement, terminal
receipt and traversal checks still apply. A missing acknowledgement or terminal
receipt is a failure, and a lost response must not trigger an automatic retry.

## Run a version 3 decision

Generate a control-aware plugin and a script for the same reviewed plan.
Pass the host's runtime environment to the generated worker. All frames
use JSON and the same bearer token as the assertion endpoint. Never send
application cookies or headers to the host. Keep host traffic out of
application sample totals. Stop on any transport error, unexpected field,
unrecognized reply, or missed deadline. Never guess a branch.

1. Before the first application request, negotiate the capability.

   ```json
   {"schemaVersion":3,"kind":"handshake","capability":"aiControlV1"}
   ```

2. Open each visit with a fresh ID. Use the reviewed node ID and source
   path. Users, iterations, attempts and enclosing loop indexes start at
   one. The loop array is empty outside loops.

   ```json
   {"schemaVersion":3,"kind":"visit-start","visitId":"v1","nodeId":"gate","path":"steps[1]","user":1,"iteration":1,"loop":[]}
   ```

3. Send the eligible HTTP response for the current list. Use a new
   observation ID for every check. A bounded check sends its own
   reviewed bodyless GET or HEAD and measures it as application traffic.

   ```json
   {"schemaVersion":3,"kind":"observation","visitId":"v1","observationId":"o1","attempt":1,"evidence":{"status":202,"body":"Awaiting review"}}
   ```

   The host evaluates the reviewed predicate locally or masks the evidence and evaluates the live question. It must
   return a boolean or an exact label declared by the author.

   ```json
   {"schemaVersion":3,"kind":"decision","observationId":"o1","value":false}
   ```

4. Verify the observation ID and type, then confirm the decision.
   Wait for the host's acknowledgement before saving a value, selecting
   a branch or starting the next effect.

   ```json
   {"schemaVersion":3,"kind":"acknowledgement","visitId":"v1","observationId":"o1"}
   ```

5. Close the visit after the selected body finishes. Report the last
   observation ID, the number of loop bodies entered, and the unselected
   child slots in authored order. Report an operational failure or
   cancellation when execution stops early. Never treat a missing
   terminal receipt as an intentional skip.

   Set `"exhausted":true` only on an `operational_failure` terminal when
   the final permitted check was acknowledged and another attempt would
   have been needed. For a true final `while` check, send the marker only
   after its body completes successfully. A failed action, expired deadline
   or cancellation omits the field, even when the last body was entered.

   ```json
   {"schemaVersion":3,"kind":"terminal","visitId":"v1","observationId":"o1","outcome":"passed","bodyCount":0,"skippedSlots":["then"]}
   ```

Each accepted frame except an observation returns HTTP 200 with exactly
`{"schemaVersion":3,"kind":"acknowledgement"}`. The host checks the
sequence against the approved plan for each user. Sampling, reusing a
previous verdict and falling back to another protocol are unavailable
for decisions.


### Browser evidence for version 3

Browser decisions use the same visit, acknowledgement and terminal frames. The
reviewed node fixes the origin and question before launch. The worker must stop
on an unexpected window or origin, invalid response, missing receipt or changed
page. A skipped branch sends no inference and performs no action. The k6 browser
worker tags host calls `miniperf_internal=runtime`; raw k6 metrics contain those
calls, so the reader must exclude them and account for browser requests separately.

Playwright and Selenium send inline masked page evidence. The evidence object
contains `schemaVersion: 2`, the matching `observationId` (1–64 characters), `mode: "decide"`,
`viewport` (width and height, each 1–2048), `elements` (at most 96 and
10 KiB serialized), and `pngBase64` (canonical base64 PNG, at most 2 MiB
decoded, matching viewport dimensions). Each element has a sequential `e-1`,
`e-2`, … `ref`, `role`, `name` (at most 128 characters), `bounds` (x, y,
width, height within the viewport), and boolean `clickable` and `editable`.
Allowed roles are button, link, img, heading, text, listitem, article, region,
generic, textbox and combobox. Optional `maskBounds` has at most 128 rectangles;
each rectangle is `[x,y,width,height]` with nonnegative dimensions.
The `labels` field must match the reviewed labels in order (at most 64
characters per label). Omit it for a boolean decision. The host validates identity,
metadata, dimensions and labels, applies masks before dispatch, and rejects
sensitive values in the question or element names.

This inline observation contains a one-pixel masked image.

```json
{"schemaVersion":3,"kind":"observation","visitId":"v1","observationId":"93ed4cce-543d-4c63-a576-fccdecf66aed","attempt":1,"evidence":{"schemaVersion":2,"mode":"decide","observationId":"93ed4cce-543d-4c63-a576-fccdecf66aed","viewport":{"width":1,"height":1},"elements":[],"pngBase64":"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGNgYGD4DwABBAEAX+XDSwAAAABJRU5ErkJggg=="}}
```

If the page changes after a successful decision, the worker can send an
`operational_failure` terminal with `staleObservationId`. Both observation
IDs must equal the UUID of the visit’s latest successful page observation.
Accept the frame only for the current open visit with no request in flight.
Settle the receipt as a target-change failure. Reject a stale ID on HTTP
evidence, a cancelled visit, or a passing terminal.

```json
{"schemaVersion":3,"kind":"terminal","visitId":"v1","observationId":"93ed4cce-543d-4c63-a576-fccdecf66aed","staleObservationId":"93ed4cce-543d-4c63-a576-fccdecf66aed","outcome":"operational_failure","skippedSlots":[],"bodyCount":0}
```

For k6 browser verified host capture, the observation asks the trusted local host to take
evidence from the bound native browser session:

```json
{"schemaVersion":3,"kind":"observation","visitId":"v1","observationId":"o1","attempt":1,"evidence":{"kind":"capture"}}
```

The host independently captures and masks the approved page, checks the
browser and observation identity, and confirms freshness before and after the
broker confirms the decision. It does not expose raw screenshots, sensitive
values, page URLs or local masking geometry in provider responses or logs. The
worker performs its local stability check after the acknowledgement and before
an authored effect. Refusal, changed evidence, cancellation and uncertain
charges are failures, never false decisions.

The current k6 browser source refuses a nonempty sensitive-value list before
navigation. Its page-based capture mode is for local qualification only: page
JavaScript can falsify metadata and masking geometry. Production requires the
independent host capture path and the launcher must prohibit `k6 archive` when
the private descriptor is present. The browser adapters, production handshake,
masking integrity, cancellation reconciliation and public release are not
qualified merely by building the source archive.
