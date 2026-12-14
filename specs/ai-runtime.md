# Runtime assertion bridge

Each plugin turns an HTTP observation into a yes/no assertion. It can use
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
accept only that protocol’s endpoint.

| `MINIPERF_RUNTIME_PROTOCOL` | Request | Attempt header |
| --- | --- | --- |
| Unset or exactly `1` | `POST /evaluate` | None. Existing hosts and workers keep their original contract. |
| Exactly `2` | `POST /v2/evaluate` | Required on the request and echoed once on a successful HTTP response. |

An empty string or any other value is invalid. Fail the check without
dispatching an evaluation. Never probe another endpoint, retry with a
different protocol or downgrade after an error.

### Request and verdict

Both versions require `Authorization: Bearer <token>` and
`Content-Type: application/json`. The JSON payload is identical.

```json
{"scenario":"checkout","stepId":"delivery","vu":1,"iteration":0,"status":202,"body":"{\"state\":\"scheduled\"}"}
```

The VU identifier is positive. Iterations start at zero. The body is a
UTF-8 string of at most 32 KiB. Only use approved endpoints and response
data. Keep instructions on the host keyed by scenario and step ID. Reject
unknown IDs, duplicate user/iteration/step combinations within a scenario,
and exhausted grants. Bound concurrency and deadlines. Sanitize evidence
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
   before invoking the provider. A new attempt cannot authorize a repeated
   identity. An attempt cannot be reused for a different identity either.
3. For either a pass or a fail, the host returns HTTP 200 with exactly one
   `X-MiniPerf-Attempt` response header containing the original value.
   Keep the single-field verdict JSON unchanged.
4. Before accepting a verdict the worker checks the header name without
   regard to case and compares the value exactly. Missing, mismatched,
   repeated or comma-joined echoes fail the check, even if the body says
   `pass`.

The attempt identifies one exchange. It grants no permissions and belongs
only in the bridge headers. Never include it in application requests,
provider prompts, verdict bodies, logs, metrics or diagnostics. Discard
the host’s set of used attempts when the grant ends.
