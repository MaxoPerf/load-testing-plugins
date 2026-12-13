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

Accept authenticated `POST /evaluate` with `Authorization: Bearer <token>`
and `Content-Type: application/json`. A request looks like this.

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
