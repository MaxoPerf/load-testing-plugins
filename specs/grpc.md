# gRPC (Locust and Gatling)

All four call types: unary, server streaming, client streaming, bidirectional. Users
bring generated stubs from their `.proto` files. TLS, mTLS (CA, cert, key),
plaintext, per-call metadata, deadline (default 60 s). No server reflection. One
sample per call (a stream is one sample), name = full method
`/package.Service/Method`, failure = status other than `OK` with the status code
name. A call interrupted because the test is stopping is not recorded, and neither is
a call the user's script cancels on purpose.

The Gatling plugin is a fork of Apache-2.0 `phiSgr/gatling-grpc` (plus the needed
parts of `phiSgr/gatling-ext`), package `com.maxoperf.gatling.grpc`. Upstream's
Kotlin binding and ScalaPB lens helpers are not carried over. Never read, decompile or
copy Gatling's own gRPC module (Enterprise Component License).

## Mock server (testkit)

Service [`echo.proto`](echo.proto) on a plaintext, a TLS and an mTLS port. The cert
directory holds `ca.pem`, `client.pem`, `client.key`, `server.pem`, `server.key`
(server SAN: `localhost`, `127.0.0.1`; keys are unencrypted PKCS#8 PEM).

- `delay_ms` delays each reply.
- Non-zero `fail_code` ends the call with that status; the message carrying it gets no
  reply.
- `count` sets the number of `ServerStream` replies.
- `auth` echoes the `authorization` metadata.
- `ClientStream` replies with the concatenated messages.
- `index` counts replies from 0 in `ServerStream` and `BidiStream`.
